@echo off
if "%DRIVER_PIN%"=="" set DRIVER_PIN=1234
java -Xmx64m -XX:+UseSerialGC -cp lib/sqlite-jdbc.jar Server.java
