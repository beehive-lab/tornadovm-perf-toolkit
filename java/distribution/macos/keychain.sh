#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The Developer ID certificate for java/dmg.sh in a keychain of its own, for the time of one build.
#   keychain.sh create FOLDER   makes FOLDER/tornado-perf-signing.keychain-db and prints NAME=value lines for dmg.sh
#   keychain.sh delete FOLDER   deletes it and the notary key; always run this, also after a failure
# create reads APPLE_CERTIFICATE_P12 (base64), APPLE_CERTIFICATE_PASSWORD, APPLE_TEAM_ID, APPLE_API_KEY_P8, APPLE_API_KEY_ID
# and APPLE_API_ISSUER_ID from the environment. The user's own keychains stay as they are: ours is added to the search
# list, because codesign looks there for the certificate chain, and macOS takes it off the list when it is deleted.
set -euo pipefail
umask 077
FOLDER=${2:?"keychain.sh create|delete FOLDER"}
KEYCHAIN=$FOLDER/tornado-perf-signing.keychain-db
P12=$FOLDER/tornado-perf-signing.p12 KEY=$FOLDER/tornado-perf-notary.p8 CA=$FOLDER/tornado-perf-signing-ca.cer

remove() {
  rm -f "$P12" "$KEY" "$CA"
  if [ -e "$KEYCHAIN" ]; then security delete-keychain "$KEYCHAIN"; fi
}

case "$1" in
  delete) remove ;;
  create)
    for name in APPLE_CERTIFICATE_P12 APPLE_CERTIFICATE_PASSWORD APPLE_TEAM_ID APPLE_API_KEY_P8 APPLE_API_KEY_ID APPLE_API_ISSUER_ID; do
      [ -n "${!name:-}" ] || { echo "$name is not set (docs/SIGNING.md)" >&2; exit 2; }
    done
    remove  # what a killed run left
    trap 'remove' ERR
    base64 --decode <<< "$APPLE_CERTIFICATE_P12" > "$P12"
    printf '%s\n' "$APPLE_API_KEY_P8" > "$KEY"
    password=$(openssl rand -hex 24)
    security create-keychain -p "$password" "$KEYCHAIN"
    security set-keychain-settings -lut 7200 "$KEYCHAIN"
    security unlock-keychain -p "$password" "$KEYCHAIN"
    security import "$P12" -k "$KEYCHAIN" -f pkcs12 -P "$APPLE_CERTIFICATE_PASSWORD" -T /usr/bin/codesign >&2
    rm -f "$P12"
    # Apple's public intermediate certificate, which a .p12 often lacks
    curl -fsS --retry 3 -o "$CA" https://www.apple.com/certificateauthority/DeveloperIDG2CA.cer
    echo "f16cd3c54c7f83cea4bf1a3e6a0819c8aaa8e4a1528fd144715f350643d2df3a  $CA" | shasum -a 256 -c - >&2
    security import "$CA" -k "$KEYCHAIN" >&2
    rm -f "$CA"
    security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$password" "$KEYCHAIN" > /dev/null
    lists=()
    while IFS= read -r k; do lists+=("$k"); done < <(security list-keychains -d user | sed 's/^ *"//; s/"$//')
    security list-keychains -d user -s ${lists[@]+"${lists[@]}"} "$KEYCHAIN"
    identity=$(security find-identity -p codesigning "$KEYCHAIN" \
      | sed -n "s/^ *[0-9]*) \([0-9A-F]\{40\}\) \"Developer ID Application: .*($APPLE_TEAM_ID)\".*/\1/p" | sort -u)
    [ "$(grep -c . <<< "$identity")" = 1 ] || {
      echo "the .p12 needs exactly one \"Developer ID Application\" certificate of team $APPLE_TEAM_ID, with its key" >&2; remove; exit 1; }
    echo "TPK_SIGN_IDENTITY=$identity"
    echo "TPK_SIGN_KEYCHAIN=$KEYCHAIN"
    echo "TPK_NOTARY_KEY=$KEY"
    echo "TPK_NOTARY_KEY_ID=$APPLE_API_KEY_ID"
    echo "TPK_NOTARY_ISSUER=$APPLE_API_ISSUER_ID" ;;
  *) echo "keychain.sh create|delete FOLDER" >&2; exit 2 ;;
esac
