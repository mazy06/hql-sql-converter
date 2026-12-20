#!/bin/sh
# Builds dist/HQL Bridge.app and a .dmg (macOS), or an app folder (Linux). Needs a JDK 21+ and Maven.
set -e
cd "$(dirname "$0")/.."
[ -n "$JAVA_HOME" ] || JAVA_HOME="$(/usr/libexec/java_home -v 21+ 2>/dev/null || dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
export JAVA_HOME
mvn -q -B -DskipTests clean package
ICON=""
[ "$(uname)" = Darwin ] && ICON="--icon packaging/icon.icns"
rm -rf dist build && mkdir -p dist build/input
cp target/hql-bridge.jar build/input/
# bin/java must stay in the runtime: the app starts the project's Hibernate in a child process.
"$JAVA_HOME/bin/jpackage" --type app-image $ICON --name "HQL Bridge" --app-version 1.0.0 --input build/input --main-jar hql-bridge.jar --main-class io.hqlbridge.Main \
  --add-modules java.se,jdk.unsupported,jdk.zipfs,jdk.crypto.ec,jdk.charsets,jdk.localedata,jdk.management \
  --jlink-options "--strip-debug --no-man-pages --no-header-files" --dest dist
if [ "$(uname)" = Darwin ]; then
  "$JAVA_HOME/bin/jpackage" --type dmg --name "HQL Bridge" --app-version 1.0.0 --app-image "dist/HQL Bridge.app" --dest dist
fi
cp target/hql-bridge.jar dist/
ls dist
