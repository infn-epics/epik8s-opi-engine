# Display engine for the dashboard backend. `phoebus` is a Phoebus folder that has been built (see README.md):
#   docker build --build-context phoebus=../phoebus-upstream -t epik8s-opi-engine .
# Run it with the beamline repository, submodules included, on /repo (read-only). It listens on 8790 for the backend only.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /build
COPY --from=phoebus /phoebus-product/target/lib /lib-all/
COPY skip-jars.txt ./
# Leave out what talks to PVs over the network: PVs come from PV web service, for reading.
RUN mkdir /lib-used && for j in /lib-all/*.jar; do basename "$j" | grep -qEf skip-jars.txt || cp "$j" /lib-used/; done
COPY src ./src
COPY resources ./classes
RUN javac -nowarn -cp '/lib-used/*' -d classes src/epik8s/engine/*.java && jar cf engine.jar -C classes .

FROM eclipse-temurin:21-jre
RUN useradd --uid 1001 --create-home engine && mkdir /work && chown engine /work
COPY --from=build /lib-used /app/lib
COPY --from=phoebus /LICENSE /app/lib/PHOEBUS-LICENSE
COPY --from=build /build/engine.jar /app/
COPY entrypoint.sh /app/
# Classes that every user's process needs, read once and shared: less memory, faster start. The options must be those the
# workers run with, and the class path the same.
COPY warmup /warmup
RUN java -XX:ArchiveClassesAtExit=/app/engine.jsa -XX:+UseSerialGC -Duser.home=/tmp/w -Dphoebus.user=/tmp/w -Dpvws=ws://127.0.0.1:9/ -cp "/app/engine.jar:$(ls /app/lib/*.jar | sort | tr '\n' ':' | sed 's/:$//')" \
      epik8s.engine.Worker /warmup --warm-up 2>/tmp/log | grep 'Warm-up done' || { cat /tmp/log; exit 1; }; rm -rf /tmp/w /tmp/log; test -s /app/engine.jsa
USER 1001
ENV ENGINE_BIND=0.0.0.0 ENGINE_WORK=/work
EXPOSE 8790
ENTRYPOINT ["/app/entrypoint.sh"]
