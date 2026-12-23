<p align="center">
  <a href="https://github.com/uselupa/lupa">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/uselupa/lupa/main/docs/brand/lupa-wordmark-dark.svg">
      <img alt="Lupa" src="https://raw.githubusercontent.com/uselupa/lupa/main/docs/brand/lupa-wordmark-light.svg" height="56">
    </picture>
  </a>
</p>

<h1 align="center">Lupa — server</h1>

<p align="center">
  <a href="https://github.com/uselupa/lupa-server/actions/workflows/cicd.yml"><img alt="CI/CD" src="https://github.com/uselupa/lupa-server/actions/workflows/cicd.yml/badge.svg"></a>
  <a href="LICENSE"><img alt="License: Apache 2.0" src="https://img.shields.io/badge/license-Apache%202.0-FF6B4A?style=flat-square"></a>
  <a href="https://github.com/uselupa/lupa-server/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/uselupa/lupa-server?style=flat-square&color=1C0F23&label=release"></a>
  <a href="https://github.com/uselupa/lupa"><img alt="Part of Lupa" src="https://img.shields.io/badge/part%20of-Lupa-FFC857?style=flat-square"></a>
</p>

<p align="center"><i>Part of <a href="https://github.com/uselupa/lupa"><b>Lupa</b></a> — watch any line of a running program. No redeploy. No restart.</i></p>

---

The Lupa server: one place to set probes for every instance of an application, with an audit trail, the HTTP interface and the web screen. The web screen is the built interface of the `lupa-web` repository: its `dist` folder is copied into `src/main/resources/dev/lupa/server/web` and the server hands those files out on its own address, so one jar or one image is enough. It carries the Java agent and the Python part of the agent so it can connect programs running on its own machine. Artifact: `dev.lupa:lupa-server:0.41.1`.

Build (needs `dev.lupa:lupa-protocol` and `dev.lupa:lupa-agent` installed locally: run `mvn -B install -DskipTests` in [lupa-protocol](https://github.com/uselupa/lupa-protocol) and [lupa-agent-java](https://github.com/uselupa/lupa-agent-java) first; keep [lupa-agent-python](https://github.com/uselupa/lupa-agent-python) next to this folder, or pass `-Dpython.agent.dir=PATH`):

    mvn -B verify

The runnable jar is `target/lupa-server.jar`. The `Dockerfile` is the server image.

## Separate web and desktop clients

By default the server only serves its own web screen; no cross-origin access is
enabled. To permit an independently hosted web UI or a Tauri desktop client,
list the origins explicitly (comma-separated):

```sh
java -jar target/lupa-server.jar --allow-origin 'https://web.example.com,tauri://localhost,http://tauri.localhost'
```

Alternatively set `LUPA_ALLOW_ORIGIN` to the same value. The command-line option
takes precedence over the environment variable. List only origins you trust.
Use the actual web origin (scheme, host and optional port, no path); Tauri uses
`tauri://localhost` or `http://tauri.localhost` on Windows with its default HTTP
scheme. If configured to use HTTPS, list `https://tauri.localhost` instead.
Wildcards, opaque `null` origins and malformed entries are refused. No desktop
origin is enabled automatically. An allowed preflight receives 204; normal API
calls still require their existing bearer token. No credentialed cookie CORS
is enabled. A native Tauri build must still be verified separately.

Part of [Lupa](https://github.com/uselupa/lupa).

---

<p align="center">
  <a href="https://github.com/uselupa/lupa">Lupa</a> ·
  <a href="https://github.com/uselupa/.github/blob/main/CONTRIBUTING.md">Contributing</a> ·
  <a href="https://github.com/uselupa/.github/blob/main/SECURITY.md">Security</a> ·
  <a href="https://github.com/uselupa/.github/blob/main/CODE_OF_CONDUCT.md">Code of conduct</a> ·
  <a href="LICENSE">Apache 2.0</a>
</p>
