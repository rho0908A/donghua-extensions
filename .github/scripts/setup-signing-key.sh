#!/usr/bin/env bash
# Creates the extension signing key and stores it, with its passwords, as Actions
# secrets on the repo, so the CI build can sign release APKs.
#
#   bash .github/scripts/setup-signing-key.sh
#
# Run this in a codespace (keytool and gh are already there), on a computer, or in
# Termux (`pkg install -y openjdk-17 gh`) straight from a phone. No secret value is
# printed, and the generated keystore is deleted when the script exits.
#
# Override the defaults with REPO=owner/repo ALIAS=name if you fork this.

set -euo pipefail

repo="${REPO:-rho0908A/donghua-extensions}"
alias_name="${ALIAS:-rho}"

for bin in keytool gh base64 od; do
  if ! command -v "$bin" >/dev/null 2>&1; then
    echo "error: $bin is not installed." >&2
    exit 1
  fi
done

if ! gh auth status >/dev/null 2>&1; then
  echo "error: gh is not logged in. Run 'gh auth login' first." >&2
  exit 1
fi

if gh secret list --repo "$repo" 2>/dev/null | awk '{ print $1 }' | grep -qx SIGNING_KEY; then
  echo "warning: $repo already has a SIGNING_KEY."
  echo "Replacing it changes the signing key, so installed extensions stop receiving updates"
  echo "until they are reinstalled."
  read -r -p "Type 'replace' to continue: " answer
  if [ "$answer" != "replace" ]; then
    echo "aborted"
    exit 1
  fi
fi

work_dir="$(mktemp -d)"
cleanup() { rm -rf "$work_dir"; }
trap cleanup EXIT

# 32 hex characters, well above the 6 that keytool requires.
store_password="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
key_password="$store_password"
keystore="$work_dir/signingkey.jks"

echo "Generating $keystore (alias: $alias_name) ..."
keytool -genkeypair \
  -keystore "$keystore" -storetype JKS \
  -alias "$alias_name" \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=$repo, O=Rho Donghua Extensions, C=US" \
  -storepass "$store_password" -keypass "$key_password" >/dev/null

keytool -list -keystore "$keystore" -storepass "$store_password" -alias "$alias_name" >/dev/null \
  || { echo "error: the generated keystore cannot be read back." >&2; exit 1; }

echo "Storing secrets on $repo ..."
gh secret set SIGNING_KEY --repo "$repo" --body "$(base64 -w0 "$keystore" 2>/dev/null || base64 "$keystore" | tr -d '\n')"
gh secret set ALIAS --repo "$repo" --body "$alias_name"
gh secret set KEY_STORE_PASSWORD --repo "$repo" --body "$store_password"
gh secret set KEY_PASSWORD --repo "$repo" --body "$key_password"

echo
echo "Secrets now on $repo:"
gh secret list --repo "$repo"

cat <<EOF

Next, build and publish the extensions:
  gh workflow run build_push.yml --repo $repo -f full_rebuild=true

Or open Actions > CI > Run workflow in the browser and tick full_rebuild.
The publish job fills the repo/index.min.json that the app reads, so the
repository URL only starts working after that run finishes.
EOF
