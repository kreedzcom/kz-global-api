FROM gradle:9.5.1-jdk25 AS build
WORKDIR /app
COPY . .
RUN chmod +x gradlew && ./gradlew buildFatJar --no-daemon

# Load the bundled decoder from the image so /tmp can stay mounted noexec.
RUN arch="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *os\.arch = //p')" \
    && jar xf build/libs/kz-global-api.jar "linux/$arch/" \
    && mv "linux/$arch"/libzstd-jni-*.so libzstd-jni.so

FROM eclipse-temurin:25-jre-alpine
RUN apk add --no-cache curl \
    && addgroup -S kzapi && adduser -S -G kzapi kzapi
WORKDIR /app
COPY --from=build /app/build/libs/kz-global-api.jar app.jar
RUN chown kzapi:kzapi app.jar
COPY --from=build /app/libzstd-jni.so libzstd-jni.so
USER kzapi
RUN ["java", "-DZstdNativePath=/app/libzstd-jni.so", "-jar", "app.jar", "--check-replay-decoder"]
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=30s --retries=3 \
    CMD curl -f http://localhost:8080/ready || exit 1
STOPSIGNAL SIGTERM
ENTRYPOINT ["java", "-DZstdNativePath=/app/libzstd-jni.so", "-jar", "app.jar"]
