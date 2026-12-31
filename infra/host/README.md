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
| `prefetch-images.sh` | pull and build every image the stack runs, ahead of a move: each download on the day is downtime |
| `migrate-export.sh` | on the old host: stop the app, pack the database, the indices that can't be rebuilt, Kibana's dashboards, GeoServer's data and the config into one file |
| `migrate-import.sh` | on the new host: restore that file, set the new network's mail relay, check it against the export's counts, start the base services |
| `verify-host.sh` | on a running host: check, without changing anything, that it has everything (services, jobs, containers, indices, the site and APIs, certificate, backups, disk, mail) |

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

6. **Data and config from the old host:** see [Moving a host](#moving-a-host).
   Before it, know what the network in front of the host lets through:
   `docker-compose.yml` publishes postgres, Elasticsearch, Kibana, GeoServer
   and others on all interfaces, and Docker's rules bypass firewalld.

7. **A certificate,** or nginx won't start. On test:
   `sudo bash infra/host/letsencrypt.sh test placeholder`. On production the
   import brings the current one (`--with-certs` at export).

8. **The app:** the deploy runner (`infra/runner/README.md`), then a deploy
   with reindex, which starts the backend and the worker. The deploy only
   restarts a proxy that is already running, so the first one starts with
   `lipas.service`, which also starts the stack after a reboot:

   ```bash
   sudo cp infra/systemd/lipas.service /etc/systemd/system/
   sudo systemctl daemon-reload && sudo systemctl enable --now lipas.service
   ```

   Then the nightly jobs, as systemd timers that run `scripts/*.sh`: the
   legacy API's index (00:30), the analytics index (04:00), the WFS views
   (00:15), a GeoServer restart (00:10), a database dump into
   `/data/backups` (02:00, 14 days kept) and, quarterly, a MapProxy cache
   purge. The deploy's reindex builds neither the legacy API's index nor
   the analytics index, so run those two once now: until then the legacy
   API answers with nothing.

   ```bash
   sudo install -m 644 infra/systemd/lipas-job@.service infra/systemd/lipas-*.timer /etc/systemd/system/
   sudo systemctl daemon-reload
   sudo systemctl enable --now $(cd infra/systemd && ls lipas-*.timer)
   sudo systemctl start --no-block lipas-job@reindex-legacy-api.service lipas-job@reindex.service
   ```

   They run in the background, the analytics index the longer:
   `journalctl -fu lipas-job@reindex` follows one. `systemctl list-timers 'lipas-*'`
   shows when each job ran and runs next, and `systemctl --failed` any that failed.

9. **Real certificate:** `sudo bash infra/host/letsencrypt.sh <env> issue`, then
   `sudo bash infra/host/letsencrypt.sh <env> renew-test`.

10. **Check the whole host:** `sudo bash infra/host/verify-host.sh <env>`.
    It changes nothing and checks what a host has been found missing:
    `lipas.service` and the timers, each job's last run, the containers
    (also half-finished replacements and the runner's Compose version), that
    every search index has documents, the site, the backend and the legacy
    API through the proxy, the certificate, the newest backup, disk space
    and the mail server. It exits 1 on any failure. A new host warns that
    some jobs haven't run yet; run it again the next day. Without `sudo` it
    skips the containers, backups and mail.

## Moving a host

The old host goes down, its data moves, the new host comes up. Users see a
break, announced in advance.

1. **Ahead of time,** on the new host: steps 1–5, then
   - the images: `sudo bash infra/host/prefetch-images.sh`. It also shows
     early whether the network lets every registry and mirror through;
   - the OSRM data, which doesn't depend on ours and takes a while:
     `cd /var/lipas/osrm && sudo bash update-data.sh`;
   - the folder the bundle goes to, owned by you:
     `sudo install -d -m 700 -o "$USER" /data/transfer`.

2. **On the old host:** `sudo bash migrate-export.sh` (add `--with-certs` for
   production). The script needn't be in the old host's checkout; download it
   from this branch. It stops the deploy runner, the proxy, the backend and
   the worker, disables `lipas.service`, and packs everything into
   `/var/lib/lipas-export/lipas-export-<host>-<time>.tar`, owned by you. It prints how to
   bring the old host back.

3. **Move the bundle** from a machine that reaches both hosts, through a
   pipe, so no copy stays in between:

   ```bash
   ssh <old-host> 'cat /var/lib/lipas-export/<bundle>.tar' | ssh <new-host> 'cat > /data/transfer/<bundle>.tar'
   ```

4. **On the new host:**
   `sudo bash infra/host/migrate-import.sh /data/transfer/<bundle>.tar --smtp-host <relay>[:<port>] --smtp-from <address>`.
   It verifies the checksums, restores everything, compares every table's
   row count and every index's document count with the export, and starts
   the base services.

   **Mail:** the old host's mail server is often out of reach from the new
   network. `--smtp-host` and `--smtp-from` replace the `SMTP_*` settings
   in `.env.sh` (port 25 unless given) and empty `SMTP_USER` and
   `SMTP_PASS`, for a relay that takes mail from the host without a login.
   The import prints the old and new settings and whether the mail server
   answers. Pick a sender whose domain's SPF lists the relay: the relay
   accepts other senders too, but Gmail may then reject the mail, and the
   bounce goes to the sender address, where it may go unseen.
   `--keep-smtp` keeps the old settings instead; the import wants one or
   the other.

   On Valtori's network (the move from JYU, 2027), with JYU's relay out of
   reach:

   ```bash
   sudo bash infra/host/migrate-import.sh /data/transfer/<bundle>.tar \
     --smtp-host mail.vyv.fi --smtp-from lipas@lvv.fi
   ```

   `mail.vyv.fi` is Valtori's internal relay (port 25, STARTTLS, no
   login). It accepts any sender, but in a test from the test host on
   2026-12-21 only the `lvv.fi` senders reached Gmail: `lvv.fi`'s SPF
   includes Valtori's relays (`_spf.vy-verkko.fi`), while `lipas.fi`,
   `liikuntapaikat.fi` and `lipasinfo.fi` have no SPF. To send as
   `@lipas.fi`, give `lipas.fi` an SPF record such as
   `v=spf1 include:_spf.vy-verkko.fi ~all` (`~all` while its mail still
   goes to JYU's servers), ideally with DKIM from Valtori, and test again.

5. **Steps 7–10** of the runbook above. In GitHub, remove the old host's
   runner before registering the new one with the same label: a label on
   two runners sends deploys to either.

6. **The old host's nightly jobs:** stop them, or they keep rebuilding its
   indices and restarting its GeoServer. On a host with the timers:
   `sudo systemctl disable --now $(systemctl list-unit-files 'lipas-*.timer' --no-legend | awk '{print $1}')`;
   on one with them in
   root's crontab, comment those lines out (`sudo crontab -e`).

7. **Delete the bundle** on both hosts. It holds personal data and secrets.

A rehearsal: `migrate-export.sh --live` stops nothing on the old host, and
`migrate-import.sh --replace` overwrites the rehearsal's data on the new
one when the real move comes. If the rehearsal got as far as running the
app, stop it on the new host first (`sudo systemctl stop lipas.service`),
and after the import deploy before starting it again: the moved database
needs the deploy's migrations before the backend starts on it.

## Production cutover

Before the DNS change:

- [Moving a host](#moving-a-host), with `--with-certs`: the new host serves
  the current certificate under the real names from the first request.
- `sudo bash infra/host/verify-host.sh prod` on the new host: it checks the
  real names against the host itself, whatever DNS says. Mail matters most
  here: logins and notifications go out through the SMTP server in
  `.env.sh`, so the new host must reach it before users arrive.
- Test the new host under the real names from outside:
  `curl --resolve lipas.fi:443:<public-address> https://lipas.fi/api/health`
- Test mail: request a login link to an outside address (Gmail, say) and
  log in with it. A relay that accepts mail can still lose it later. On
  Valtori's network it should come from `lipas@lvv.fi`.
- DNS: every name in `letsencrypt.sh` must point to the new address. Names
  that are CNAMEs to the old server have to change too: `api`,
  `liikuntapaikat`, `uimahallit` and `jaahallit.lipas.fi` point to
  `lipas-prod.cc.jyu.fi` (as of 2026-12-21). Lower the TTL a few days
  ahead, and check that no outside service lets in only the old server's
  address.
- Backups: the new host's own dump (`lipas-backup-db.timer`) starts on its
  first night. Whatever backed up the old host stops with it, so check what
  the new host's provider backs up, and whether that covers `/data`.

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

Then `verify-host.sh prod` once more, and again the next morning, when
every nightly job and the first backup have run.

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
