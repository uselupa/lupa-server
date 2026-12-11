# Lupa server image. Build context: the root of the lupa repository after scripts/build.sh
# (see its docker-compose.yml), so build/lupa-server.jar exists.
# A full JDK, not a JRE: connecting programs that already run needs the attach tools.
FROM eclipse-temurin:21-jdk

RUN groupadd --system lupa && useradd --system --gid lupa --create-home --home-dir /home/lupa lupa \
 && mkdir -p /home/lupa/data && chown -R lupa:lupa /home/lupa

COPY --chown=lupa:lupa build/lupa-server.jar /opt/lupa/lupa-server.jar

USER lupa
WORKDIR /home/lupa
EXPOSE 7400
VOLUME ["/home/lupa/data"]

# Listens on every address inside the container; publish the port to 127.0.0.1 or put a TLS proxy in front.
ENTRYPOINT ["java", "-jar", "/opt/lupa/lupa-server.jar", "--bind", "0.0.0.0", "--port", "7400", "--data", "/home/lupa/data"]
