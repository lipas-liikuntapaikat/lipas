#!/usr/bin/env bash
# Download and build every image the stack runs, ahead of time. Safe to run
# again, and before .env.sh exists.
#
#   sudo bash infra/host/prefetch-images.sh
#
# On the day of a move every download is downtime, and a registry or package
# mirror the network blocks is better found days before. Pulls the images
# docker-compose.yml names, and builds the three it builds on the host: the
# proxy (nginx with brotli: Debian's mirror, GitHub, nginx.org),
# Elasticsearch with its ICU plugin (Elastic's registry and downloads) and
# htpasswd (Alpine's mirror). The deploy runner's image comes with
# infra/runner.
set -euo pipefail

LIPAS_DIR=/var/lipas

step() { echo; echo "== $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "run with sudo"
[[ -f $LIPAS_DIR/docker-compose.yml ]] || die "no LIPAS checkout in $LIPAS_DIR"
systemctl is-active --quiet docker || die "Docker isn't running (install-docker.sh)"
cd "$LIPAS_DIR"
if [[ -f .env.sh ]]; then
  set -a
  # shellcheck source=/dev/null
  . ./.env.sh
  set +a
fi
# Without .env.sh compose warns about each unset variable; pulling and
# building use none of them.
quiet() { grep -v 'variable is not set' || true; }

step "Pull"
docker compose pull --ignore-buildable 2>&1 | quiet

step "Build"
docker compose build --pull 2>&1 | quiet

step "Check"
missing=()
while read -r image; do
  if docker image inspect "$image" >/dev/null 2>&1; then
    printf '  %-55s %s\n' "$image" "$(docker image inspect -f '{{.Size}}' "$image" | numfmt --to=iec)"
  else
    missing+=("$image")
  fi
done < <(docker compose config --images 2>/dev/null | sort -u)
((${#missing[@]} == 0)) || die "not on this host: ${missing[*]}"
echo "all images present; $(docker system df --format '{{.Type}}: {{.Size}}' | sed -n 1p)"
