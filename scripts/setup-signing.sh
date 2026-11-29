#!/usr/bin/env bash
# Creates the release keystore and stores it, its alias and its password as GitHub Actions secrets.
# Run it once, on your Mac, after the GitHub repo exists (it finds Homebrew's openjdk@17 itself):
#
#   scripts/setup-signing.sh [keystore path]     # default ~/Documents/android-mdns-release.jks
#
# The password goes to the clipboard (never to the terminal) so you can paste it into 1Password.
set -euo pipefail

repo="${REPO:-kelsin/android-mdns}"
keystore="${1:-$HOME/Documents/android-mdns-release.jks}"
alias="android-mdns"

# macOS ships a /usr/bin/keytool stub that only says "Unable to locate a Java Runtime", so use the JDK's own keytool,
# finding Homebrew's openjdk@17 through env.sh when JAVA_HOME isn't set.
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/keytool" ]; then
  # shellcheck source=scripts/env.sh
  . "$(dirname "$0")/env.sh" >/dev/null
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/keytool" ]; then
  echo "No JDK found: brew install openjdk@17, or set JAVA_HOME" >&2
  exit 1
fi
keytool() { "$JAVA_HOME/bin/keytool" "$@"; }

for tool in gh openssl; do
  command -v "$tool" >/dev/null || { echo "$tool not found" >&2; exit 1; }
done
if [ -e "$keystore" ]; then
  echo "$keystore already exists; not overwriting it. Move it away first if you really want a new key." >&2
  exit 1
fi

# PKCS12 keystores use one password for the store and the key.
KEYSTORE_PASSWORD="$(openssl rand -base64 48 | tr -dc 'A-Za-z0-9' | cut -c1-32)"
export KEYSTORE_PASSWORD

umask 077
keytool -genkeypair -keystore "$keystore" -storetype PKCS12 -alias "$alias" \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=android-mdns" \
  -storepass:env KEYSTORE_PASSWORD -keypass:env KEYSTORE_PASSWORD

# gh reads each value from stdin, so none of them reach the command line or the terminal.
base64 < "$keystore" | gh secret set ANDROID_KEYSTORE_BASE64 --repo "$repo"
printf '%s' "$KEYSTORE_PASSWORD" | gh secret set ANDROID_KEYSTORE_PASSWORD --repo "$repo"
printf '%s' "$KEYSTORE_PASSWORD" | gh secret set ANDROID_KEY_PASSWORD --repo "$repo"
printf '%s' "$alias" | gh secret set ANDROID_KEY_ALIAS --repo "$repo"

echo
echo "Keystore: $keystore"
echo "Alias:    $alias"
keytool -list -v -keystore "$keystore" -storepass:env KEYSTORE_PASSWORD -alias "$alias" | grep -E 'SHA256:' | sed 's/^[[:space:]]*/Certificate /'
echo
echo "Save in 1Password: the keystore file (attach it), the alias, and the password (store and key use the same one)."
if command -v pbcopy >/dev/null; then
  printf '%s' "$KEYSTORE_PASSWORD" | pbcopy
  read -r -p "The password is on the clipboard. Press Enter once it's saved to clear the clipboard. "
  printf '' | pbcopy
else
  read -r -p "No pbcopy here. Press Enter to show the password once, on this terminal only. "
  printf '%s\n' "$KEYSTORE_PASSWORD" >/dev/tty
fi
