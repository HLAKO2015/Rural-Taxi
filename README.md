Rural Taxi - simple web app (Java + SQLite + HTML/CSS, a little browser JavaScript for GPS)

 ![alt](https://github.com/HLAKO2015/Rural-Taxi/blob/main/Design/Rural%20Taxi%20Design.drawio.png?raw=true)

Steps to run Application: 

Run:      ./run.sh   (Windows: run.bat)
Open:     http://localhost:8080          passenger page
          http://localhost:8080/driver   driver page (default PIN 1234)
Change the PIN:  DRIVER_PIN=5678 ./run.sh      Change the port: PORT=9000 ./run.sh

Files:
  Server.java        whole backend (web server + SQLite + API)
  public/index.html  passenger page
  public/driver.html driver page
  public/style.css   styling
  lib/sqlite-jdbc.jar  SQLite driver
  taxi.db            created automatically on first run

Note: phones only share GPS on https:// or localhost. When you put this on a real server, put it behind https.

PUBLIC HOSTING
  - Set a strong DRIVER_PIN (the default 1234 prints a warning).
  - The server listens on the PORT environment variable and keeps data at DB_PATH (default taxi.db).
  - Put taxi.db on a persistent disk/volume, otherwise requests are lost on restart.
  - Use a host that gives you https (Render, Fly.io, Railway, or a VPS with Caddy).
  - A Dockerfile is included (set DB_PATH to a path on the persistent volume, e.g. /data/taxi.db).

