#!/bin/sh
# Makes the permanent key that test builds are signed with, so that a new build
# installs over the old one. Run it once, on a computer you trust.
#
#   sh new-key.sh [FOLDER]
#
# Needs keytool, which comes with any Java, or Docker. With the GitHub command
# line signed in (gh auth login) it stores the two repository secrets by itself.
# Otherwise it says what to paste where. Keep a copy of FOLDER: without the key,
# the app can never be updated in place again.
set -eu
umask 077
repo=NikolasDmn/crate
folder=${1:-crate-signing-key}
if [ -e "$folder" ]; then
  echo "$folder is already there. It may hold the key in use, so nothing was changed." >&2
  exit 1
fi
mkdir -p "$folder"
folder=$(cd "$folder" && pwd)
od -An -N24 -tx1 /dev/urandom | tr -d ' \n' > "$folder/password.txt"

make_key() {
  "$@" -genkeypair -keystore "$at/crate.jks" -storepass:file "$at/password.txt" -alias crate \
    -keyalg RSA -keysize 4096 -validity 10950 -dname "CN=crate"
}
if command -v keytool >/dev/null; then
  at=$folder
  make_key keytool
elif command -v docker >/dev/null; then
  at=/key
  make_key docker run --rm --user "$(id -u):$(id -g)" -v "$folder:/key" eclipse-temurin:21-jre keytool
else
  rm -r "$folder"
  echo "Install Java or Docker first." >&2
  exit 1
fi
base64 < "$folder/crate.jks" | tr -d '\n' > "$folder/crate.jks.base64"

echo "The key is in $folder. Keep a copy somewhere safe, and never in the repository."
if command -v gh >/dev/null && gh auth status >/dev/null 2>&1; then
  gh secret set ANDROID_KEY --repo "$repo" < "$folder/crate.jks.base64"
  gh secret set ANDROID_KEY_PASSWORD --repo "$repo" < "$folder/password.txt"
  echo "GitHub has it now. The next build uses it."
else
  echo "At https://github.com/$repo/settings/secrets/actions add two secrets:"
  echo "  ANDROID_KEY           the contents of $folder/crate.jks.base64"
  echo "  ANDROID_KEY_PASSWORD  the contents of $folder/password.txt"
fi
