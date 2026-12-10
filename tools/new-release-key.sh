#!/usr/bin/env bash
# Makes a new release signing key for OpenOSC Android and the value of the
# KEYSTORE_SET secret (base64 of "keystoreBase64|storePassword|keyAlias|keyPassword").
# Needs keytool (comes with any Java JDK or Android Studio) and openssl.
#
#   bash tools/new-release-key.sh [folder]
#
# Keep the folder safe and back it up (password manager, offline copy):
# without this keystore you can never publish an update that installs over the app.
set -euo pipefail
OUT="${1:-$HOME/openosc-release-key}"
ALIAS=openosc
mkdir -p "$OUT"; chmod 700 "$OUT"
KS="$OUT/openosc-release.jks"
if [ -e "$KS" ]; then echo "$KS already exists: not overwriting it." >&2; exit 1; fi
PASS=$(openssl rand -base64 30 | tr -d '/+=\n' | cut -c1-32)
keytool -genkeypair -v -keystore "$KS" -storetype PKCS12 -alias "$ALIAS" \
  -keyalg RSA -keysize 4096 -validity 10000 -storepass "$PASS" -keypass "$PASS" \
  -dname "CN=OpenOSC Android" >/dev/null
printf 'store password: %s\nkey alias: %s\nkey password: %s\n' "$PASS" "$ALIAS" "$PASS" > "$OUT/passwords.txt"
printf '%s|%s|%s|%s' "$(base64 < "$KS" | tr -d '\n')" "$PASS" "$ALIAS" "$PASS" | base64 | tr -d '\n' > "$OUT/KEYSTORE_SET.txt"
chmod 600 "$OUT"/*
echo "Done. In $OUT:"
echo "  openosc-release.jks  the key (back it up!)"
echo "  passwords.txt        its passwords (back them up too)"
echo "  KEYSTORE_SET.txt     paste its contents as the KEYSTORE_SET secret:"
echo "  https://github.com/smokkelaar/openosc-android/settings/secrets/actions/new"
echo "Then delete KEYSTORE_SET.txt."
