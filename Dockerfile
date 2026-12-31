FROM node:24.22.3-bookworm-slim AS frontend
WORKDIR /app
COPY frontend/package*.json ./
RUN npm ci
COPY frontend/index.html frontend/demo.html frontend/tsconfig.json frontend/vite.config.ts ./
COPY frontend/src/ ./src/
COPY frontend/public/ ./public/
COPY frontend/compress-assets.mjs frontend/export-demo.mjs frontend/build-linked-demo.mjs ./
RUN npm run build && node compress-assets.mjs dist/assets /frontend-br dist/demo.html dist/demo-app.html dist/index.html

FROM eclipse-temurin:25.0.5.1_2-jdk-noble AS build
WORKDIR /app
COPY backend/gradlew backend/build.gradle backend/settings.gradle ./
COPY backend/gradle/wrapper/ ./gradle/wrapper/
COPY backend/src/main/ ./src/main/
COPY --from=frontend /app/dist /frontend-dist
COPY --from=frontend /frontend-br/ ./src/main/resources/oneul-br/
RUN ./gradlew --no-daemon -PfrontendDist=/frontend-dist bootJar

FROM eclipse-temurin:25.0.5.1_2-jre-noble
WORKDIR /app
COPY --from=build /app/build/libs/*.jar /app/shareroom.jar
RUN install -d -m 0700 -o 10001 -g 1000 /var/lib/shareroom/meeting-failures
ENV SHAREROOM_INCIDENT_SPOOL=/var/lib/shareroom/meeting-failures
USER 10001:1000
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=45", "-jar", "/app/shareroom.jar"]
