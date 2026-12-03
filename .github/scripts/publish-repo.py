import gzip
import hashlib
import html
import json
import os
import re
import struct
import subprocess
import sys
from functools import cache
from pathlib import Path
from zipfile import ZipFile

from google.protobuf import json_format

import index_pb2

APPLICATION_ICON_320_REGEX = re.compile(r"^application-icon-320:'([^']+)'", re.MULTILINE)
LANGUAGE_REGEX = re.compile(r"aniyomi-([^.]+)")


@cache
def aapt() -> Path:
    *_, build_tools = (Path(os.environ["ANDROID_HOME"]) / "build-tools").iterdir()
    return build_tools / "aapt"


def u32(data: bytes, offset: int) -> int:
    return struct.unpack_from("<I", data, offset)[0]


def u64(data: bytes, offset: int) -> int:
    return struct.unpack_from("<Q", data, offset)[0]


def signing_key(apk: Path) -> str:
    """SHA-256 of the APK signing certificate, the value the app expects in an index signingKey.

    The APK signing block (APK Signature Scheme v2) holds the DER certificate, so this mirrors
    what the app hashes without needing aapt/apksigner or the keystore itself.
    """
    data = apk.read_bytes()
    eocd = data.rfind(b"PK\x05\x06")
    if eocd == -1:
        sys.exit(f"{apk.name} is not a zip archive")
    central_directory = u32(data, eocd + 16)

    magic = b"APK Sig Block 42"
    if data[central_directory - 16 : central_directory] != magic:
        sys.exit(f"{apk.name} has no APK signing block (was it signed?)")
    block_size = u64(data, central_directory - 24)
    pairs_start = central_directory - block_size
    pairs_end = central_directory - 24
    if data[central_directory - 8 - block_size : pairs_start] != struct.pack("<Q", block_size):
        sys.exit(f"{apk.name} has a malformed APK signing block")

    v2_block = None
    offset = pairs_start
    while offset < pairs_end:
        pair_size = u64(data, offset)
        pair_id = u32(data, offset + 8)
        if pair_id == 0x7109871A:  # APK Signature Scheme v2
            v2_block = data[offset + 12 : offset + 8 + pair_size]
        offset += 8 + pair_size
    if v2_block is None:
        sys.exit(f"{apk.name} has no APK Signature Scheme v2 signature")

    # v2 block: length-prefixed sequence of signers, each holding signed data with the certificates
    signer_size = u32(v2_block, 4)
    signer = v2_block[8 : 8 + signer_size]
    signed_data_size = u32(signer, 0)
    signed_data = signer[4 : 4 + signed_data_size]
    # signed data: length-prefixed digests, then length-prefixed certificates
    digests_size = u32(signed_data, 0)
    certificates_offset = 4 + digests_size
    first_certificate_size = u32(signed_data, certificates_offset + 4)
    certificate = signed_data[
        certificates_offset + 8 : certificates_offset + 8 + first_certificate_size
    ]
    return hashlib.sha256(certificate).hexdigest()

# Artifacts downloaded from the build jobs: one APK per extension plus the source metadata JSON
# emitted by each assembleRelease (assembleDebug in a PR check without the signing key).
ARTIFACTS_DIR = Path.home() / "apk-artifacts"

# The checked-out `repo` branch we publish into (the working directory).
REPO_DIR = Path.cwd()
REPO_APK_DIR = REPO_DIR / "apk"
REPO_ICON_DIR = REPO_DIR / "icon"
REPO_APK_DIR.mkdir(parents=True, exist_ok=True)
REPO_ICON_DIR.mkdir(parents=True, exist_ok=True)

APK_BASE_URL = "https://cdn.jsdelivr.net/gh/rho0908A/donghua-extensions@repo/apk"
ICON_BASE_URL = "https://cdn.jsdelivr.net/gh/rho0908A/donghua-extensions@repo/icon"

to_delete: list[str] = json.loads(sys.argv[1])
# Every extension was rebuilt from scratch: the build output is the source of truth, so
# nothing is carried over from the published index. This is what drops extensions deleted
# from the source tree, which a diff against the empty tree can't see.
full_rebuild = sys.argv[2] == "true"

# Drop apks/icons for modules that were deleted or rebuilt (rebuilt ones are re-added below).
for module in to_delete:
    for file in REPO_APK_DIR.glob(f"aniyomi-{module}-v*.*.apk"):
        print(f"removing {file.name}")
        file.unlink(missing_ok=True)
    for file in REPO_ICON_DIR.glob(f"eu.kanade.tachiyomi.animeextension.{module}.png"):
        print(f"removing {file.name}")
        file.unlink(missing_ok=True)

# Build index entries for the freshly built apks. Each extension's metadata comes from the
# source-info JSON emitted by its assembleRelease task (see GenerateSourceInfoTask); its APK is a
# sibling in the same build dir. aapt reads the icon out of the APK
new_extensions: list[index_pb2.Extension] = []
new_signing_keys: set[str] = set()

for info_file in ARTIFACTS_DIR.glob("**/keiyoushi-source-info.json"):
    with info_file.open(encoding="utf-8") as f:
        info = json.load(f)
    package_name = info["packageName"]
    apk = next((info_file.parent / "outputs/apk").glob("*/*.apk"))

    apk_name = apk.name.replace("-release.apk", ".apk")
    published_apk = REPO_APK_DIR / apk_name
    published_apk.write_bytes(apk.read_bytes())
    new_signing_keys.add(signing_key(published_apk))

    badging = subprocess.check_output(
        [aapt(), "dump", "--include-meta-data", "badging", apk]
    ).decode()
    application_icon = APPLICATION_ICON_320_REGEX.search(badging).group(1)
    with (
        ZipFile(apk) as z,
        z.open(application_icon) as i,
        (REPO_ICON_DIR / f"{package_name}.png").open("wb") as f,
    ):
        f.write(i.read())

    new_extensions.append(
        index_pb2.Extension(
            name=info["name"],
            packageName=package_name,
            resources=index_pb2.Resources(
                apkUrl=f"{APK_BASE_URL}/{apk_name}",
                iconUrl=f"{ICON_BASE_URL}/{package_name}.png",
            ),
            extensionLib=info["extensionLib"],
            versionCode=info["versionCode"],
            versionName=info["versionName"],
            contentWarning=info["contentWarning"],
            isTorrent=info["isTorrent"],
            sources=[
                index_pb2.Source(
                    id=int(source["id"]),
                    name=source["name"],
                    language=source["lang"],
                    homeUrl=source["baseUrl"],
                    mirrorUrls=source.get("mirrorUrls", []),
                )
                for source in info["sources"]
            ],
        )
    )

# Merge with the already-published index, dropping the deleted/rebuilt modules.
with REPO_DIR.joinpath("index.json").open() as f:
    remote_proto = json_format.Parse(f.read(), index_pb2.Index())

all_extensions = [
    ext
    for ext in remote_proto.extensionList.extensions
    if not full_rebuild
    and not any(ext.packageName.endswith(f".{module}") for module in to_delete)
]
all_extensions.extend(new_extensions)
all_extensions.sort(key=lambda ext: ext.packageName)

# Drop files no index entry points to, e.g. those of extensions a full rebuild removed:
# their modules are gone from src/, so they never reach to_delete.
referenced = {
    REPO_APK_DIR: {ext.resources.apkUrl.rsplit("/", 1)[-1] for ext in all_extensions},
    REPO_ICON_DIR: {f"{ext.packageName}.png" for ext in all_extensions},
}
for directory, keep in referenced.items():
    for file in directory.iterdir():
        if file.name not in keep:
            print(f"removing unreferenced {file.relative_to(REPO_DIR)}")
            file.unlink()

# The index must carry the fingerprint of the key that actually signed the built APKs,
# not a hardcoded one: the app refuses to install an APK signed by another key.
# Nothing rebuilt keeps the published key, e.g. a run that only drops deleted extensions.
if len(new_signing_keys) > 1:
    sys.exit(f"Built APKs are signed with different keys: {sorted(new_signing_keys)}")

index = index_pb2.Index(
    name="Rho",
    badgeLabel="Rho",
    signingKey=new_signing_keys.pop() if new_signing_keys else remote_proto.signingKey,
    contact=index_pb2.Contact(
        website="https://github.com/rho0908A/donghua-extensions"
    ),
    extensionList=index_pb2.ExtensionList(extensions=all_extensions),
)

with REPO_DIR.joinpath("index.json").open("w", encoding="utf-8") as f:
    f.write(
        json_format.MessageToJson(
            index,
            always_print_fields_with_no_presence=False,
            preserving_proto_field_name=True,
        )
    )

with REPO_DIR.joinpath("index.pb").open("wb") as f:
    f.write(gzip.compress(index.SerializeToString(deterministic=True), mtime=0))


def get_legacy_lang(ext) -> str:
    apk_filename = ext.resources.apkUrl.split("/")[-1]
    lang = LANGUAGE_REGEX.search(apk_filename).group(1)
    if len(ext.sources) == 1:
        source_language = ext.sources[0].language
        if (
            source_language != lang
            and source_language not in {"all", "other"}
            and lang not in {"all", "other"}
        ):
            lang = source_language
    return lang


legacy_json_index = [
    {
        "name": f"Aniyomi: {ext.name}",
        "pkg": ext.packageName,
        "apk": ext.resources.apkUrl.split("/")[-1],
        "lang": get_legacy_lang(ext),
        "code": ext.versionCode,
        "version": ext.versionName,
        "nsfw": 1 if ext.contentWarning > 1 else 0,
        "torrent": 1 if ext.isTorrent else 0,
        "sources": [
            {
                "name": source.name,
                "lang": source.language,
                "id": str(source.id),
                "baseUrl": source.homeUrl,
            }
            for source in ext.sources
        ],
    }
    for ext in all_extensions
]

with REPO_DIR.joinpath("index.min.json").open("w", encoding="utf-8") as f:
    json.dump(legacy_json_index, f, ensure_ascii=False, separators=(",", ":"))

with REPO_DIR.joinpath("index.html").open("w", encoding="utf-8") as f:
    f.write(
        '<!DOCTYPE html>\n<html>\n<head>\n<meta charset="UTF-8">\n<title>apks</title>\n</head>\n<body>\n<pre>\n'
    )
    for ext in all_extensions:
        apk_escaped = html.escape(ext.resources.apkUrl)
        name_escaped = html.escape(f"Aniyomi: {ext.name}")
        f.write(f'<a href="{apk_escaped}">{name_escaped}</a>\n')
    f.write("</pre>\n</body>\n</html>\n")
