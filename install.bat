set MAPPINGS_VERSION=1.0.3
cd "%~dp0"
rd /s /q "build\BTW_dev"
rd /s /q "build\tmp\BTW_dev"
call gradlew.bat --no-daemon downloadAssets
echo Please wait...
mkdir custom_mappings
mkdir build_BTW\tmp\BTW_dev
echo Please wait...
call gradlew.bat --no-daemon copyBtwJar
del "%userprofile%\.gradle\caches\fabric-loom\1.6.4\minecraft-merged-intermediary.jar"
%SystemRoot%\System32\tar.exe -xf build_BTW/tmp/BTW_dev/BTW-CE-mappings.jar -C custom_mappings
%SystemRoot%\System32\tar.exe -xf "%~f1" -C build_BTW/tmp/BTW_dev
java -jar libs/tiny-remapper-0.8.6+local-fat.jar "build_BTW/tmp/BTW_dev/BTW-CE-Intermediary.zip" "build_BTW/BTW_dev/BTW-CE-Intermediary.zip" custom_mappings/mappings/mappings.tiny intermediary named "%userprofile%/.gradle/caches/fabric-loom/1.6.4/minecraft-merged-intermediary.jar" >nul
java -jar libs/tiny-remapper-0.8.6+local-fat.jar "build_BTW/tmp/BTW_dev/BTW-CE-Intermediary.jar" "build_BTW/BTW_dev/BTW-CE-Intermediary.jar" custom_mappings/mappings/mappings.tiny intermediary named "%userprofile%/.gradle/caches/fabric-loom/1.6.4/minecraft-merged-intermediary.jar" >nul
%SystemRoot%\System32\tar.exe -xf "build_BTW/BTW_dev/BTW-CE-Intermediary.zip" -C build_BTW/BTW_dev
%SystemRoot%\System32\tar.exe -xf "build_BTW/BTW_dev/BTW-CE-Intermediary.jar" -C build_BTW/BTW_dev
del build_BTW\BTW_dev\BTW-CE-Intermediary.jar
%SystemRoot%\System32\tar.exe -a -cf ../BTW_dev.zip *
cd ..
rd /s /q "BTW_dev"
mkdir "BTW_dev"
move BTW_dev.zip BTW_dev\BTW_dev.zip
cd ..
move build\tmp\BTW_dev\BTW-CE-Intermediary-javadoc.jar build\BTW_dev\BTW_dev-javadoc.jar
rd /s /q "build\tmp\BTW_dev"
echo Done!
PAUSE