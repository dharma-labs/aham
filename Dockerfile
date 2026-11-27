FROM eclipse-temurin:21-jdk

WORKDIR /app
COPY . .

RUN chmod +x gradlew && ./gradlew --no-daemon installDist || true

EXPOSE 8765
# The web UI is served from ./web by aham.ServerKt
CMD ["./gradlew", "--no-daemon", "runWeb"]
