# Sets JAVA_HOME and ANDROID_HOME for the current shell only, from the Homebrew installs in the README:
#
#   source scripts/env.sh
#
# Nothing is written to your shell profile; open a new shell and it's gone.

if command -v brew >/dev/null 2>&1; then
  _jdk="$(brew --prefix openjdk@17)"
  if [ -d "$_jdk/libexec/openjdk.jdk/Contents/Home" ]; then
    JAVA_HOME="$_jdk/libexec/openjdk.jdk/Contents/Home" # macOS
  else
    JAVA_HOME="$_jdk/libexec" # Homebrew on Linux
  fi
  # The android-commandlinetools cask keeps the SDK (and installs sdkmanager's packages) here.
  ANDROID_HOME="$(brew --prefix)/share/android-commandlinetools"
  unset _jdk
fi

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
  echo "env.sh: no JDK found; brew install openjdk@17, or set JAVA_HOME first" >&2
elif [ -z "${ANDROID_HOME:-}" ] || [ ! -d "$ANDROID_HOME" ]; then
  echo "env.sh: no Android SDK found; brew install android-commandlinetools, or set ANDROID_HOME first" >&2
else
  export JAVA_HOME ANDROID_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
  echo "JAVA_HOME=$JAVA_HOME"
  echo "ANDROID_HOME=$ANDROID_HOME"
fi
