# Host setup (RHEL 9) and Let's Encrypt

Scripts for bringing up a new RHEL 9 host for the LIPAS stack and getting its
TLS certificate from Let's Encrypt. Run them as root with `sudo`, from the
checkout. Each one is safe to run again.

| Script | What it does |
|---|---|
| `prepare-host.sh` | firewalld http + https, `vm.max_map_count` for Elasticsearch, an SELinux label on `/data` if it has none, `/var/lipas` as a bind mount of `/data/lipas`, the checkout readable for containers, base tools |
| `probe-port.sh` | a throwaway "hello" web server, to test a port from the Internet |
| `install-docker.sh` | Docker Engine with its data (and containerd's) on `/data`, SELinux labels included |
| `letsencrypt.sh` | certbot: network test, placeholder certificate, issue, renewal test, status |
| `letsencrypt-deploy-hook.sh` | run by certbot after each new certificate: install it for nginx and reload |

## A new host, in order

1. **Checkout on `/data`.** `/var` is small on these hosts, so the checkout
   lives in `/data/lipas`. The next step makes it appear at `/var/lipas`,
   where deploys, cron jobs and the systemd unit expect it.

   ```bash
   sudo dnf install -y git
   sudo git clone https://github.com/lipas-liikuntapaikat/lipas.git /data/lipas
   cd /data/lipas
   ```

2. **Base setup:** `sudo bash infra/host/prepare-host.sh`, then `cd /var/lipas`
   for the rest.

3. **Port 80 from the Internet:** `sudo bash infra/host/probe-port.sh 80`, then
   open `http://<public-address>/` on a phone on mobile data. A VPN may route
   your laptop through the same network as the server, which proves nothing.
   Ctrl-C when done.

4. **Let's Encrypt can reach the host,** before Docker exists:
   `sudo bash infra/host/letsencrypt.sh <test|prod> network-test`.
   It needs DNS pointing to the host, so on production it only works after
   the DNS change.

5. **Docker:** `sudo bash infra/host/install-docker.sh`

6. **Before the first `docker compose up`:**
   - `.env.sh`: copy it from the old host and review it.
     `LIPAS_PROXY_SERVICE=proxy-dev` on test, `proxy` on production.
   - A certificate, or nginx won't start. On test:
     `sudo bash infra/host/letsencrypt.sh test placeholder`. On production: copy the
     current certificate and key into `certs/` (see below).
   - Published ports: `docker-compose.yml` publishes postgres, Elasticsearch,
     Kibana, GeoServer and others on all interfaces, and Docker's rules bypass
     firewalld. Know what the network in front of the host lets through.

7. **Start the stack** with `lipas.service` (`infra/systemd/`).

8. **Real certificate:** `sudo bash infra/host/letsencrypt.sh <env> issue`, then
   `sudo bash infra/host/letsencrypt.sh <env> renew-test`.

## Production cutover

Before the DNS change:

- Steps 1–3 and 5–7, with the current production certificate and key copied
  into `certs/server.crt` and `certs/server.key` (`chmod 600` the key). The
  site then works under its real names from the first request.
- Test the new host under the real names from outside:
  `curl --resolve lipas.fi:443:<public-address> https://lipas.fi/api/health`
- DNS: every name in `letsencrypt.sh` must point to the new address. Names
  that are CNAMEs to the old server have to change too. Lower the TTL a few
  days ahead.

After the DNS change:

```bash
sudo bash infra/host/letsencrypt.sh prod issue --expect-ip <public-address>
sudo bash infra/host/letsencrypt.sh prod renew-test
```

`issue` refuses while any name still resolves elsewhere, and does a staging
dry run before asking for the real certificate. Let's Encrypt allows only 5
failed validations per name per hour; staging failures don't count. If
anything fails, the copied certificate keeps serving: fix it and run `issue`
again. The old server keeps its own certificate.

## How it works

- **`/var/lipas`** is a bind mount of `/data/lipas`, set in `/etc/fstab`.
  Not a symlink: systemd sets no `$PWD`, so at boot Compose would see the
  link's target, `/data/lipas`, while deploys see `/var/lipas`. Compose stores
  each bind mount's host path and recreates a container when it changes, so
  every reboot would make the next deploy restart postgres, Elasticsearch and
  the rest.
- **File modes:** these hosts set umask 027 for everyone, and `sudo` keeps it,
  so files that `sudo git` writes are readable by root only. nginx's workers,
  logstash, kibana and postgres's init scripts read checkout files as their
  own users. `prepare-host.sh` makes tracked files readable by all; after
  pulling by hand with `sudo`, run it again. Deploys run git inside the runner
  container, which should have Docker's default umask 022: check the modes of
  changed files after the first deploy.
- **Challenges:** certbot writes challenge files into `/var/lipas/acme`.
  `docker-compose.yml` mounts that folder into the proxy as `/var/www/acme`,
  and every port-80 server block in `nginx/proxy*.conf` serves
  `/.well-known/acme-challenge/` from it. On hosts that don't run certbot the
  folder is empty and the path returns 404.
- **Renewal:** `certbot-renew.timer` from the EPEL package runs
  `certbot renew` twice a day. certbot renews well before expiry.
- **Installing a certificate:** after each new certificate, certbot runs
  `/usr/local/sbin/lipas-letsencrypt-deploy-hook`, a copy of
  `letsencrypt-deploy-hook.sh`. It copies the certificate and key into
  `certs/`, checks with `nginx -t` and reloads nginx, with no restart. If the
  check fails it puts the previous pair back (kept as `*.prev`).
- **Why certbot runs on the host:** reloading nginx in the proxy container
  is a `docker exec` away from the host. A certbot container would need the
  Docker socket, which amounts to root on the host. The EPEL package also
  gets updates with the rest of the host and brings its own timer.

## Changes

- **Names:** edit `DOMAINS` in `letsencrypt.sh`, then run `issue`.
  certbot replaces the certificate under the same name (`lipas`).
- **The hook script:** run `issue` to install the new copy. It leaves a
  certificate that isn't due alone.

## When something is wrong

- `sudo bash infra/host/letsencrypt.sh <env> status`: what certbot holds, the
  timer, and what nginx serves.
- `/var/log/letsencrypt/letsencrypt.log` and `journalctl -u certbot-renew`
- Let's Encrypt no longer emails before expiry, so nothing else warns you if
  renewals fail.
