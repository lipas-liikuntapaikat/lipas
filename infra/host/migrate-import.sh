#!/usr/bin/env bash
# Restore a bundle from migrate-export.sh on a NEW host, after
# prepare-host.sh and install-docker.sh.
#
#   sudo bash infra/host/migrate-import.sh BUNDLE.tar MAIL [--replace]
#
# Puts .env.sh and nginx/htpasswd (and the certificate, if the bundle has
# one) in place, with the mail settings MAIL says, restores the database,
# the Elasticsearch indices, Kibana's saved objects and GeoServer's
# data_dir, checks them against the counts taken at export, and starts the
# base services. The backend, the worker and
# the proxy are left to the first deploy, which also runs the migrations and
# rebuilds the search and LOI indices.
#
# MAIL, one of:
#   --smtp-host HOST[:PORT] --smtp-from ADDRESS
#               the new network's mail relay (port 25 unless given) and the
#               sender, in place of the old host's SMTP_* settings in
#               .env.sh. SMTP_USER and SMTP_PASS are emptied: this is for a
#               relay that takes mail from the host without a login. Mail
#               reaches Gmail and the like only from a domain whose SPF
#               lists the relay.
#   --keep-smtp keep the old host's mail settings
#
#   --replace   overwrite what an earlier import left: the database is
#               dropped, the indices deleted, data_dir and the config files
#               kept aside with a .bak-<time> suffix. Without it the import
#               stops at the first thing already there.
set -euo pipefail

LIPAS_DIR=/var/lipas
TRANSFER_DIR=/data/transfer
# pg_restore errors that are expected: db/init-db.sh has already created
# these in the fresh database. Any other error stops the import.
EXPECTED_RESTORE_ERRORS='schema "topology" already exists|function "st_force_[23]d" already exists'

BUNDLE=
REPLACE=false
KEEP_SMTP=false
NEW_SMTP_HOST= NEW_SMTP_PORT=25 NEW_SMTP_FROM=
while (($#)); do
  case $1 in
    --replace) REPLACE=true ;;
    --keep-smtp) KEEP_SMTP=true ;;
    --smtp-host|--smtp-from)
      (($# >= 2)) || { echo "$1 needs a value" >&2; exit 2; }
      if [[ $1 == --smtp-host ]]; then
        NEW_SMTP_HOST=${2%%:*}
        [[ $2 != *:* ]] || NEW_SMTP_PORT=${2#*:}
      else
        NEW_SMTP_FROM=$2
      fi
      shift ;;
    -h|--help) sed -n '2,/^set -euo/p' "$0" | sed '$d; s/^# \{0,1\}//'; exit 0 ;;
    -*) echo "unknown argument: $1" >&2; exit 2 ;;
    *) [[ -z $BUNDLE ]] || { echo "one bundle at a time" >&2; exit 2; }; BUNDLE=$1 ;;
  esac
  shift
done

step() { echo; echo "== $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }
stamp=$(date +%Y%m%d-%H%M%S)
# Keep a file that is about to be replaced; refuse without --replace.
set_aside() {
  local path=$1
  [[ -e $path ]] || return 0
  $REPLACE || die "$path already exists. Run with --replace to keep it as $path.bak-$stamp and continue."
  mv -- "$path" "$path.bak-$stamp"
  echo "kept the old one as $path.bak-$stamp"
}

[[ $EUID -eq 0 ]] || die "run with sudo"
usage="usage: migrate-import.sh BUNDLE.tar {--smtp-host HOST[:PORT] --smtp-from ADDRESS | --keep-smtp} [--replace]"
[[ -n $BUNDLE && -f $BUNDLE ]] || die "$usage"
if $KEEP_SMTP; then
  [[ -z $NEW_SMTP_HOST$NEW_SMTP_FROM ]] || die "--keep-smtp or --smtp-host/--smtp-from, not both"
else
  [[ -n $NEW_SMTP_HOST && -n $NEW_SMTP_FROM ]] ||
    die "say where mail goes: --smtp-host and --smtp-from, or --keep-smtp for the old host's settings
$usage"
  # Written into .env.sh unquoted, and sourced: plain names only.
  [[ $NEW_SMTP_HOST =~ ^[A-Za-z0-9.-]+$ ]] || die "--smtp-host: not a host name: $NEW_SMTP_HOST"
  [[ $NEW_SMTP_PORT =~ ^[0-9]+$ ]] || die "--smtp-host: not a port: $NEW_SMTP_PORT"
  [[ $NEW_SMTP_FROM =~ ^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+$ ]] || die "--smtp-from: not an address: $NEW_SMTP_FROM"
fi
[[ -f $LIPAS_DIR/docker-compose.yml ]] || die "no LIPAS checkout in $LIPAS_DIR (see README.md)"
systemctl is-active --quiet docker || die "Docker isn't running (install-docker.sh)"
started=$(date +%s)

step "Unpack and verify"
name=$(basename "$BUNDLE" .tar)
[[ -d $TRANSFER_DIR ]] || install -d -m 700 "$TRANSFER_DIR"
work="$TRANSFER_DIR/$name"
[[ ! -e $work ]] || rm -rf -- "$work"
tar -C "$TRANSFER_DIR" -xf "$BUNDLE"
[[ -f $work/MANIFEST && -f $work/SHA256SUMS ]] || die "$BUNDLE isn't a migrate-export.sh bundle"
(cd "$work" && sha256sum --quiet -c SHA256SUMS) || die "checksums don't match: the bundle is damaged"
sed 's/^/  /' "$work/MANIFEST"
grep -qx 'live=true' "$work/MANIFEST" &&
  echo "NOTE: a --live export: the old host kept running, so recent writes may be missing."

step "Config"
cd "$LIPAS_DIR"
# Set NAME=VALUE in an env file: replace its line, or add one.
set_env() {
  local file=$1 name=$2 value=$3
  awk -v n="$name" -v v="$value" '
    BEGIN { re = "^[[:space:]]*(export[[:space:]]+)?" n "=" }
    $0 ~ re { if (!done) print "export " n "=" v; done = 1; next }
    { print }
    END { if (!done) print "export " n "=" v }' "$file" > "$file.tmp"
  mv -- "$file.tmp" "$file"
}
# A NAME's value in an env file, unquoted. Not for secrets: it gets printed.
env_value() { sed -nE "s/^[[:space:]]*(export[[:space:]]+)?$2=//p" "$1" | tail -1 | tr -d "\"'"; }
mail_settings() {
  local port
  port=$(env_value "$1" SMTP_PORT)
  echo "$(env_value "$1" SMTP_HOST), port ${port:-25}, from $(env_value "$1" SMTP_FROM)"
}
env_new="$work/config/.env.sh.new"
cp -- "$work/config/.env.sh" "$env_new"
if ! $KEEP_SMTP; then
  set_env "$env_new" SMTP_HOST "$NEW_SMTP_HOST"
  set_env "$env_new" SMTP_PORT "$NEW_SMTP_PORT"
  set_env "$env_new" SMTP_FROM "$NEW_SMTP_FROM"
  set_env "$env_new" SMTP_USER ""
  set_env "$env_new" SMTP_PASS ""
fi
if [[ -f .env.sh ]] && cmp -s .env.sh "$env_new"; then
  echo ".env.sh: already this one"
else
  set_aside .env.sh
  install -m 600 -o root -g root "$env_new" .env.sh
  echo ".env.sh installed"
fi
if $KEEP_SMTP; then
  echo "mail: $(mail_settings "$env_new") (the old host's)"
else
  echo "mail: $(mail_settings "$env_new"), no login (was: $(mail_settings "$work/config/.env.sh"))"
fi
smtp_host=$(env_value "$env_new" SMTP_HOST) smtp_port=$(env_value "$env_new" SMTP_PORT)
if timeout 10 bash -c "exec 3<>/dev/tcp/$smtp_host/${smtp_port:-25}" 2>/dev/null; then
  echo "the mail server answers"
else
  echo "NOTE: $smtp_host:${smtp_port:-25} doesn't answer from here: login links and invitations won't go out"
fi
if [[ -f $work/config/nginx/htpasswd ]]; then
  if ! cmp -s nginx/htpasswd "$work/config/nginx/htpasswd" 2>/dev/null; then
    set_aside nginx/htpasswd
    # nginx's workers read it, as their own user.
    install -m 644 "$work/config/nginx/htpasswd" nginx/htpasswd
  fi
  echo "nginx/htpasswd installed"
fi
if [[ -f $work/config/certs/server.crt ]]; then
  if ! cmp -s certs/server.crt "$work/config/certs/server.crt" 2>/dev/null; then
    set_aside certs/server.crt
    set_aside certs/server.key
    install -m 644 "$work/config/certs/server.crt" certs/server.crt
    install -m 600 "$work/config/certs/server.key" certs/server.key
  fi
  echo "certificate installed: $(openssl x509 -in certs/server.crt -noout -enddate)"
fi
# Names only: values may be secrets.
jyu_vars=$(sed -nE 's/^[[:space:]]*(export[[:space:]]+)?([A-Za-z_][A-Za-z0-9_]*)=.*jyu\.fi.*/\2/p' .env.sh | sort -u | tr '\n' ' ')
[[ -z $jyu_vars ]] || echo "NOTE: these point at the old network (jyu.fi) and may not work from here: $jyu_vars"
set -a
# shellcheck source=/dev/null
. ./.env.sh
set +a
: "${DB_SUPERUSER:?not set in .env.sh}" "${DB_NAME:?not set in .env.sh}"

step "Database"
pg() { docker compose exec -T postgres "$@"; }
psql_q() { pg psql -U "$DB_SUPERUSER" -d "$DB_NAME" -Atc "$1"; }
wait_for_postgres() {
  # A fresh volume runs db/init-db.sh on a server that listens only on the
  # socket, then restarts. TCP answers once that is over.
  local i
  for i in $(seq 120); do
    pg pg_isready -q -h 127.0.0.1 2>/dev/null && return 0
    sleep 2
  done
  die "postgres didn't come up: docker compose logs postgres"
}
docker compose up -d postgres
wait_for_postgres
tables=$(psql_q "select count(*) from pg_tables where schemaname = 'public' and tablename <> 'spatial_ref_sys'")
if ((tables > 0)); then
  $REPLACE || die "the database already has $tables tables. Run with --replace to drop it and restore again."
  echo "dropping the database volume from the earlier import"
  docker compose rm -sf postgres
  mapfile -t vols < <(docker volume ls -q --filter label=com.docker.compose.project="$(basename "$LIPAS_DIR")" \
                        --filter label=com.docker.compose.volume=pgdata)
  ((${#vols[@]} == 1)) || die "expected one pgdata volume, found: ${vols[*]:-none}"
  docker volume rm "${vols[0]}" >/dev/null
  docker compose up -d postgres
  wait_for_postgres
fi
docker compose cp "$work/db.dump" postgres:/tmp/db.dump
set +e
pg pg_restore -U "$DB_SUPERUSER" -d "$DB_NAME" -j 4 /tmp/db.dump > "$work/pg_restore.log" 2>&1
set -e
pg rm -f /tmp/db.dump
unexpected=$(grep -E '^pg_restore: error:' "$work/pg_restore.log" | grep -vE "$EXPECTED_RESTORE_ERRORS" || true)
[[ -z $unexpected ]] || die "pg_restore: errors other than the expected ones:
$unexpected
(full log: $work/pg_restore.log)"
echo "restored ($(grep -cE '^pg_restore: error:' "$work/pg_restore.log" || true) expected errors: objects init-db.sh had already made)"
pg vacuumdb -q -U "$DB_SUPERUSER" -d "$DB_NAME" --analyze-only -j 4
psql_q "
  select table_schema || '.' || table_name || '|' ||
         (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from %I.%I',
            table_schema, table_name), false, true, '')))[1]::text
  from information_schema.tables
  where table_type = 'BASE TABLE'
    and table_schema not in ('pg_catalog', 'information_schema')
  order by 1" > "$work/db.counts.restored"
if diff "$work/db.counts" "$work/db.counts.restored" > "$work/db.counts.diff"; then
  echo "row counts match in all $(wc -l < "$work/db.counts") tables"
else
  sed 's/^/  /' "$work/db.counts.diff"
  grep -qx 'live=true' "$work/MANIFEST" || die "row counts differ from the export (above)"
  echo "row counts differ (a --live export; expected)"
fi
if [[ -s $work/db.open-jobs ]]; then
  echo "open jobs at export, run by the worker once it starts:"
  sed 's/^/  /' "$work/db.open-jobs"
fi

step "Elasticsearch"
es() { docker compose exec -T elasticsearch curl -sf "$@"; }
docker compose up -d --wait elasticsearch
if [[ -s $work/es/indices ]]; then
  # fd 3: docker compose run/exec below read standard input.
  while read -r index alias count <&3; do
    if es "localhost:9200/$index" >/dev/null 2>&1; then
      $REPLACE || die "index $index already exists. Run with --replace to delete and restore it."
      es -X DELETE "localhost:9200/$index" >/dev/null
    fi
    for type in settings mapping data; do
      file="/in/$index.$type.json" extra=()
      if [[ $type == data ]]; then
        file="$file.gz"
        extra=(--fsCompress --limit=5000)
      fi
      docker compose run --rm --no-deps -T -v "$work/es:/in:z" elasticdump \
        --input="$file" --output="http://elasticsearch:9200/$index" --type="$type" "${extra[@]}" \
        < /dev/null >> "$work/es/elasticdump.log" 2>&1 ||
        die "elasticdump failed for $index ($type); see $work/es/elasticdump.log"
    done
    es -X POST "localhost:9200/$index/_refresh" >/dev/null
    got=$(es "localhost:9200/_cat/count/$index?h=count" | tr -d '[:space:]')
    [[ $got == "$count" ]] || die "$index: $count documents exported, $got restored"
    if [[ $alias != - ]]; then
      es -X POST 'localhost:9200/_aliases' -H 'Content-Type: application/json' \
        -d "{\"actions\":[{\"add\":{\"index\":\"$index\",\"alias\":\"$alias\"}}]}" >/dev/null
    fi
    printf '  %-45s %-18s %s documents\n' "$index" "${alias/#-/}" "$got"
  done 3< "$work/es/indices"
else
  echo "the bundle has no indices"
fi

step "GeoServer: data_dir"
if [[ -d geoserver/data_dir && -n $(ls -A geoserver/data_dir) ]]; then
  set_aside geoserver/data_dir
fi
rm -rf geoserver/data_dir
tar -C geoserver -xpzf "$work/geoserver-data_dir.tar.gz" --numeric-owner
echo "$(du -sh geoserver/data_dir | cut -f1) restored"

step "Base services"
services=(geoserver mapproxy logstash kibana)
osrm_missing=()
for profile in car bicycle foot; do
  if compgen -G "osrm/$profile/*.osrm*" >/dev/null; then
    services+=("osrm-$profile")
  else
    osrm_missing+=("$profile")
  fi
done
docker compose up -d --wait "${services[@]}"
echo "running: ${services[*]}"

if [[ -s $work/kibana.ndjson ]]; then
  step "Kibana: saved objects"
  for i in $(seq 90); do
    docker compose exec -T kibana curl -sf 'localhost:5601/kibana/api/status' >/dev/null 2>&1 && break
    ((i < 90)) || die "Kibana didn't come up: docker compose logs kibana"
    sleep 2
  done
  # Through standard input: a file copied into the container would be
  # root's, and Kibana's own user couldn't remove it afterwards.
  result=$(docker compose exec -T kibana curl -s -X POST \
    'localhost:5601/kibana/api/saved_objects/_import?overwrite=true' \
    -H 'kbn-xsrf: true' --form 'file=@-;filename=kibana.ndjson' < "$work/kibana.ndjson")
  [[ $result == *'"success":true'* ]] || die "Kibana's import failed: ${result:0:500}"
  echo "imported: ${result:0:80}"
fi

step "Done in $(( ($(date +%s) - started) / 60 )) min"
cat <<EOF
Next:
EOF
[[ -f certs/server.crt ]] ||
  echo "  - certificate: sudo bash infra/host/letsencrypt.sh <test|prod> placeholder"
((${#osrm_missing[@]} == 0)) ||
  echo "  - OSRM data (${osrm_missing[*]}): cd $LIPAS_DIR/osrm && sudo bash update-data.sh, then docker compose up -d osrm-car osrm-bicycle osrm-foot"
cat <<EOF
  - the deploy runner (infra/runner/README.md), with the old host's label;
    remove the old runner in GitHub first
  - a deploy with reindex: migrations, backend, worker, and the search and
    LOI indices
  - then the proxy: sudo systemctl enable --now lipas.service (the deploy
    only restarts a proxy that is already running)
  - the nightly jobs and the first legacy API and analytics indices
    (infra/host/README.md, step 8): until then the legacy API is empty
  - check the whole host: sudo bash infra/host/verify-host.sh <test|prod>
  - delete the bundle on both hosts once all is well:
      sudo rm -r $work $BUNDLE
EOF
