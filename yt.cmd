@echo off
rem Launcher. Portable: uses the bundled Java in tools\jre when present, so another PC needs nothing installed.
rem Keeps temp files on this drive and trusts the Windows certificate store (corporate proxies).
setlocal
set "ROOT=%~dp0"
set "TEMP=%ROOT%.tmp"
set "TMP=%ROOT%.tmp"
if not exist "%ROOT%.tmp" mkdir "%ROOT%.tmp"

set "JAVA=%ROOT%tools\jre\bin\java.exe"
if not exist "%JAVA%" set "JAVA=%ROOT%tools\jdk\bin\java.exe"
if not exist "%JAVA%" (
  where java >nul 2>nul || (
    echo Java 21+ not found. Run setup.ps1 ^(downloads a portable Java into tools\jre^) or install Java 21.
    exit /b 1
  )
  set "JAVA=java"
)

if not exist "%ROOT%target\ytagent.jar" (
  where mvn >nul 2>nul || (
    echo target\ytagent.jar is missing. Run setup.ps1 first ^(it downloads a JDK + Maven and builds the app^).
    exit /b 1
  )
  pushd "%ROOT%"
  call mvn -q -DskipTests package || (popd & exit /b 1)
  popd
)
"%JAVA%" -Dytagent.home="%ROOT%." -Djava.io.tmpdir="%ROOT%.tmp" -Djavax.net.ssl.trustStoreType=Windows-ROOT -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -jar "%ROOT%target\ytagent.jar" %*
