# Builds dist\HQL SQL Converter\HQL SQL Converter.exe and a .zip. Needs a JDK 21+ (JAVA_HOME) and Maven.
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
if (-not $env:JAVA_HOME) { throw "Definis JAVA_HOME vers un JDK 21 ou plus." }
mvn -q -B -DskipTests clean package
if ($LASTEXITCODE -ne 0) { throw "La compilation a echoue." }
Remove-Item -Recurse -Force dist, build -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force dist, build\input | Out-Null
Copy-Item target\hql-sql-converter.jar build\input\
# bin\java.exe must stay in the runtime: the app starts the project's Hibernate in a child process.
& "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --icon packaging\icon.ico --name "HQL SQL Converter" --app-version 1.0.0 --input build\input --main-jar hql-sql-converter.jar --main-class io.hqlsqlconverter.Main `
  --add-modules "java.se,jdk.unsupported,jdk.zipfs,jdk.crypto.ec,jdk.charsets,jdk.localedata,jdk.management" `
  --jlink-options "--strip-debug --no-man-pages --no-header-files" --dest dist
if ($LASTEXITCODE -ne 0) { throw "jpackage a echoue." }
Compress-Archive -Path "dist\HQL SQL Converter" -DestinationPath "dist\HQL-SQL-Converter-windows.zip" -Force
Copy-Item target\hql-sql-converter.jar dist\
Get-ChildItem dist
