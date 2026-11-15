FROM eclipse-temurin:21-jdk
WORKDIR /app
COPY Server.java ./
COPY lib ./lib
COPY public ./public
RUN javac -cp lib/sqlite-jdbc.jar Server.java && mkdir -p /data
ENV PORT=8080
ENV DB_PATH=/data/taxi.db
EXPOSE 8080
CMD ["java", "-Xmx64m", "-XX:+UseSerialGC", "-cp", ".:lib/sqlite-jdbc.jar", "Server"]
