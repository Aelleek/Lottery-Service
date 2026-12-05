# 개인 사용 릴리스 앱 이미지(docs/11-personal-release.md 8절).
# 먼저 호스트에서 ./gradlew bootJar로 jar를 만든 뒤 docker compose -f docker-compose.personal.yml build로 만든다.
FROM eclipse-temurin:17-jre
RUN groupadd --system lottery && useradd --system --gid lottery --home /app lottery \
    && mkdir -p /app/config /data/journal && chown -R lottery:lottery /app /data
WORKDIR /app
COPY build/libs/lottery-service-*-SNAPSHOT.jar /app/app.jar
USER lottery
ENV TZ=Asia/Seoul
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
