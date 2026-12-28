# MockServer as a systemd service

## What it demonstrates

Running the executable jar under systemd on a Linux VM. `mockserver.service` uses a
dynamic, unprivileged user, a read-only view of the file system and
`/var/lib/mockserver` as its only writable directory (dynamically generated TLS
certificates go there). `mockserver.properties` turns metrics on, stops unmatched
requests being proxied and refuses forwards to private addresses.

- **Exposure:** MockServer listens on port 1080 on every interface, and anyone who can
  reach it can create, change or clear expectations through `/mockserver/*`. Allow
  only your teams' networks to port 1080 in the host or cloud firewall (for example
  `sudo ufw allow from 10.20.0.0/16 to any port 1080 proto tcp`), and for anything
  wider turn on
  [control-plane authentication](https://www.mock-server.com/mock_server/control_plane_authorisation.html)
  (mTLS, JWT, OIDC or Basic). To listen on one address only, add
  `mockserver.localBoundIP=<address>` to `mockserver.properties`.

- **Memory:** `-Xmx512m` sits inside `MemoryMax=1G`; the rest is needed outside the
  heap (thread stacks, Netty buffers, metaspace). Raise both together.
- **Shutdown:** without a persistence property such as `mockserver.persistExpectations`
  the JVM exits at once on `SIGTERM`, with status 143 (listed in
  `SuccessExitStatus`). With one, it drains in-flight requests for up to
  `mockserver.stopDrainMillis` (15 s); `TimeoutStopSec=30` leaves room for that.
- **Health:** liveness is `PUT /mockserver/status`; readiness (initializers loaded) is
  `GET /mockserver/ready`. Point a load balancer health check at `/mockserver/ready`.

## Prerequisites

- A Linux host with systemd and Java 17 or later at `/usr/bin/java`
- `curl` and `sudo`

## Run

```bash
sudo mkdir -p /opt/mockserver /etc/mockserver
sudo curl -fsSL -o /opt/mockserver/mockserver-netty-no-dependencies-9.4.1.jar \
  https://repo1.maven.org/maven2/org/mock-server/mockserver-netty-no-dependencies/9.4.1/mockserver-netty-no-dependencies-9.4.1.jar
sudo ln -sfn /opt/mockserver/mockserver-netty-no-dependencies-9.4.1.jar /opt/mockserver/mockserver.jar
sudo cp mockserver.properties /etc/mockserver/mockserver.properties
sudo cp mockserver.service /etc/systemd/system/mockserver.service
sudo systemd-analyze verify /etc/systemd/system/mockserver.service
sudo systemctl daemon-reload
sudo systemctl enable --now mockserver
curl -fsS -o /dev/null -w '%{http_code}\n' -X PUT http://localhost:1080/mockserver/status
```

To upgrade, download the new jar, repoint the `mockserver.jar` link and run
`sudo systemctl restart mockserver`.

## Expected output

```
200
```

`systemctl status mockserver` shows `active (running)`.
