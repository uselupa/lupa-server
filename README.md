# Lupa — server

The Lupa server: one place to set probes for every instance of an application, with an audit trail, the HTTP interface and the web screen. It carries the Java agent and the Python part of the agent so it can connect programs running on its own machine. Artifact: `dev.lupa:lupa-server:0.18.0`.

Build (needs `dev.lupa:lupa-protocol` and `dev.lupa:lupa-agent` installed locally: run `mvn -B install -DskipTests` in [lupa-protocol](https://github.com/lupa-dev/lupa-protocol) and [lupa-agent-java](https://github.com/lupa-dev/lupa-agent-java) first; keep [lupa-agent-python](https://github.com/lupa-dev/lupa-agent-python) next to this folder, or pass `-Dpython.agent.dir=PATH`):

    mvn -B verify

The runnable jar is `target/lupa-server.jar`. The `Dockerfile` is the server image.

Part of [Lupa](https://github.com/lupa-dev/lupa).
