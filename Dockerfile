# 앱 이미지. 빌드: docker build -t oneulmwohae-app .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# 의존성 받는 층을 소스와 분리해서, 소스만 바뀌면 다시 받지 않게 한다
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null
COPY src src
RUN ./gradlew --no-daemon bootJar -x test

FROM eclipse-temurin:21-jre
RUN useradd --system --no-create-home app
USER app
WORKDIR /app
COPY --from=build /src/build/libs/*-SNAPSHOT.jar app.jar
EXPOSE 8080
# 작은 서버(1GB)에서도 DB와 같이 돌 수 있게 힙을 컨테이너 메모리 비율로 잡는다
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "app.jar"]
