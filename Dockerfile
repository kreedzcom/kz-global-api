FROM gradle:9.5.1-jdk25 AS build
WORKDIR /app
COPY . .
RUN chmod +x gradlew && ./gradlew buildFatJar --no-daemon

# Load the bundled decoder from the image so /tmp can stay mounted noexec.
RUN set -eu; \
    arch="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *os\.arch = //p')"; \
    archive=/app/build/libs/kz-global-api.jar; \
    library="$(jar tf "$archive" | grep -E "^linux/$arch/libzstd-jni-[^/]+\.so$")"; \
    jar xf "$archive" "$library"; \
    mv "$library" /app/libzstd-jni.so

FROM eclipse-temurin:25-jre-noble
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system kzapi \
    && useradd --system --gid kzapi --no-create-home --shell /usr/sbin/nologin kzapi
WORKDIR /app
COPY --from=build --chown=kzapi:kzapi /app/build/libs/kz-global-api.jar app.jar
COPY --from=build /app/libzstd-jni.so /app/libzstd-jni.so
ENV JAVA_TOOL_OPTIONS="-DZstdNativePath=/app/libzstd-jni.so"
USER kzapi
RUN ["java", "-jar", "app.jar", "--check-replay-decoder"]
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=30s --retries=3 \
    CMD curl -f http://localhost:8080/ready || exit 1
STOPSIGNAL SIGTERM
ENTRYPOINT ["java", "-jar", "app.jar"]
