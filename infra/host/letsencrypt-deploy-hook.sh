#!/usr/bin/env bash
# certbot deploy hook: put a newly issued or renewed certificate where the
# nginx proxy reads it, then reload nginx.
#
# letsencrypt.sh installs a copy as /usr/local/sbin/lipas-letsencrypt-deploy-hook
# and passes it to certbot with --deploy-hook, which stores it in the
# certificate's renewal config. From then on `certbot renew` (the
# certbot-renew.timer) runs it after every renewal. It's a copy, not a link
# into the checkout, because it runs as root.
#
# certbot sets RENEWED_LINEAGE to /etc/letsencrypt/live/<cert-name>.
set -euo pipefail

LIPAS_DIR=${LIPAS_DIR:-/var/lipas}
CERTS=$LIPAS_DIR/certs
LINEAGE=${RENEWED_LINEAGE:?RENEWED_LINEAGE is not set: certbot runs this hook}

log() { echo "lipas-deploy-hook: $*" >&2; }

# Copy, never symlink: the files in live/ are links into archive/, which is
# outside the folder that is mounted into the proxy container. New files take
# the certs folder's SELinux label; a file moved in from /etc/letsencrypt would
# keep its own.
install -m 0644 "$LINEAGE/fullchain.pem" "$CERTS/server.crt.new"
install -m 0600 "$LINEAGE/privkey.pem" "$CERTS/server.key.new"

# Keep the previous pair for one rollback. Older keys stay in
# /etc/letsencrypt/archive, so no more copies are kept here.
for f in server.crt server.key; do
  if [[ -e $CERTS/$f ]]; then
    cp -p "$CERTS/$f" "$CERTS/$f.prev"
  fi
done
mv -f "$CERTS/server.key.new" "$CERTS/server.key"
mv -f "$CERTS/server.crt.new" "$CERTS/server.crt"
log "installed $(openssl x509 -in "$CERTS/server.crt" -noout -subject -enddate | tr '\n' ' ')"

rollback() {
  if [[ -e $CERTS/server.crt.prev && -e $CERTS/server.key.prev ]]; then
    mv -f "$CERTS/server.crt.prev" "$CERTS/server.crt"
    mv -f "$CERTS/server.key.prev" "$CERTS/server.key"
    log "rolled back to the previous certificate"
  fi
}

# The proxy service is `proxy` on prod and `proxy-dev` on dev/test. No
# `docker compose` here: compose needs the sourced .env.sh, `docker` doesn't.
mapfile -t proxies < <(
  for svc in proxy proxy-dev; do
    docker ps --filter "label=com.docker.compose.service=$svc" --format '{{.Names}}'
  done
)

if [[ ${#proxies[@]} -eq 0 ]]; then
  log "no running proxy container; nginx loads the new certificate when it starts"
  exit 0
fi

for c in "${proxies[@]}"; do
  # nginx -t loads the certificate and key, so it also catches a pair that
  # doesn't match.
  if ! docker exec "$c" nginx -t -q; then
    log "nginx -t failed in $c with the new certificate"
    rollback
    exit 1
  fi
  docker exec "$c" nginx -s reload
  log "reloaded nginx in $c"
done
