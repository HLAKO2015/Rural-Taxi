#!/bin/sh
# Starts Rural Taxi on http://localhost:8080  (change with PORT, driver PIN with DRIVER_PIN)
DRIVER_PIN="${DRIVER_PIN:-1234}" java -Xmx64m -XX:+UseSerialGC -cp lib/sqlite-jdbc.jar Server.java
