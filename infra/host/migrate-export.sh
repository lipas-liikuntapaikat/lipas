#!/usr/bin/env bash
# Export a LIPAS host's data and config, to move them to a new host. Run on
# the OLD host; migrate-import.sh restores the result on the new one.
#
#   sudo bash infra/host/migrate-export.sh [--live] [--with-certs] [--out DIR]
#
# By default the app goes down first: the deploy runner, the proxy, the
# backend and the worker stop, and lipas.service is disabled, so nothing
# writes after the dump and neither a reboot nor a deploy brings the app
# back. The database, Elasticsearch, Kibana and GeoServer keep running for
# the export. The output ends with the commands that undo this.
#
#   --live        stop nothing: a rehearsal, for sizes and timings. Writes
#                 made during the export may be missing from the copy.
#   --with-certs  include certs/server.crt and server.key (the production
#                 move: the new host serves the old certificate until Let's
#                 Encrypt takes over)
#   --out DIR     where to write the bundle (default /var/lib/lipas-export,
#                 on /var: on the old hosts /var/tmp is a small disk of its own)
#
# The bundle is one tar, readable only by the user who ran sudo: it holds
# the database (personal data) and .env.sh (secrets). Move it over ssh and
# delete it after the import.
#
# What it holds: a pg_dump of the database with each table's row count; the
# Elasticsearch indices that can't be rebuilt from the database; Kibana's
# saved objects; GeoServer's data_dir without its tile cache; .env.sh and
# nginx/htpasswd. Everything else is rebuilt on the new host: the search,
# LOI, analytics and legacy indices from the database, OSRM from
# OpenStreetMap, the MapProxy and GeoWebCache caches as they are used.
set -euo pipefail

LIPAS_DIR=/var/lipas
# Indices that can't be rebuilt from the database. An alias is followed to
# its index, and the import recreates the alias.
STATIC_ALIASES=(diversity vaestoruutu_1km vaestoruutu_250m)
STATIC_INDICES=(city_stats schools subsidies lipas_kb_v1 assistant_logs)

LIVE=false
WITH_CERTS=false
OUT=/var/lib/lipas-export
while (($#)); do
  case $1 in
    --live) LIVE=true ;;
    --with-certs) WITH_CERTS=true ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    -h|--help) sed -n '2,/^set -euo/p' "$0" | sed '$d; s/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

step() { echo; echo "== $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "run with sudo"
[[ -f $LIPAS_DIR/docker-compose.yml && -f $LIPAS_DIR/.env.sh ]] ||
  die "no LIPAS checkout with .env.sh in $LIPAS_DIR"
# 711: the user the bundle is handed to must reach it by name to copy it off;
# nobody else can list the folder, and the bundle itself is theirs alone (600).
[[ -d $OUT ]] || install -d -m 711 "$OUT"
cd "$LIPAS_DIR"
set -a
# shellcheck source=/dev/null
. ./.env.sh
set +a
: "${DB_SUPERUSER:?not set in .env.sh}" "${DB_NAME:?not set in .env.sh}"
: "${LIPAS_PROXY_SERVICE:?not set in .env.sh}"

# Room for the work folder and the tar made from it, before anything stops:
# twice the database and the static indices as they are on disk, which is
# more than their dumps take.
db_bytes=$(docker compose exec -T postgres psql -U "$DB_SUPERUSER" -d "$DB_NAME" -Atc \
  "select pg_database_size(current_database())")
es_names=$(IFS=,; echo "${STATIC_ALIASES[*]},${STATIC_INDICES[*]}")
es_bytes=$(docker compose exec -T elasticsearch curl -sf \
  "localhost:9200/$es_names/_stats/store?ignore_unavailable=true&filter_path=_all.primaries.store.size_in_bytes" |
  grep -o '[0-9]\+' || echo 0)
need=$(( 2 * (db_bytes + es_bytes) ))
free=$(( $(df --output=avail -k "$OUT" | tail -n 1) * 1024 ))
((free > need)) ||
  die "$OUT has $((free >> 20)) MB free, the export needs about $((need >> 20)) MB. Use --out on a bigger disk."
echo "room: $((need >> 20)) MB needed, $((free >> 20)) MB free in $OUT"

name="lipas-export-$(hostname -s)-$(date +%Y%m%d-%H%M)"
work="$OUT/$name"
[[ ! -e $work && ! -e $work.tar ]] || die "$work already exists"
mkdir -m 700 "$work" "$work/es" "$work/config"
runner=()
stopped=false
cleanup() {
  local rc=$?
  [[ -n ${work:-} && -d $work ]] && rm -rf -- "$work"
  if ((rc != 0)) && $stopped; then
    echo "The app on this host was stopped. To bring it back:" >&2
    rollback >&2
  fi
}
rollback() {
  echo "  sudo systemctl enable --now lipas.service"
  ((${#runner[@]})) && echo "  sudo docker start ${runner[*]}"
  return 0
}
trap cleanup EXIT

started=$(date +%s)
mf() { echo "$1=$2" >> "$work/MANIFEST"; }
mf source_host "$(hostname -f)"
mf created "$(date --iso-8601=seconds)"
mf git_commit "$(git -c safe.directory="$LIPAS_DIR" rev-parse HEAD 2>/dev/null || echo unknown)"
mf proxy_service "$LIPAS_PROXY_SERVICE"
mf live "$LIVE"

step "Stop the app"
if $LIVE; then
  echo "--live: nothing stopped"
else
  mapfile -t runner < <(docker ps -q --filter label=com.docker.compose.project=lipas-runner)
  stopped=true
  if ((${#runner[@]})); then
    # restart: unless-stopped, so it stays stopped across reboots too.
    docker stop "${runner[@]}" >/dev/null
    echo "deploy runner stopped"
  fi
  docker compose stop "$LIPAS_PROXY_SERVICE" backend worker
  if systemctl is-enabled --quiet lipas.service 2>/dev/null; then
    systemctl disable lipas.service
  fi
fi

step "Database"
docker compose exec -T postgres pg_dump -U "$DB_SUPERUSER" -d "$DB_NAME" -Fc > "$work/db.dump"
# Every table's row count, for the import to compare against.
docker compose exec -T postgres psql -U "$DB_SUPERUSER" -d "$DB_NAME" -Atc "
  select table_schema || '.' || table_name || '|' ||
         (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from %I.%I',
            table_schema, table_name), false, true, '')))[1]::text
  from information_schema.tables
  where table_type = 'BASE TABLE'
    and table_schema not in ('pg_catalog', 'information_schema')
  order by 1" > "$work/db.counts"
docker compose exec -T postgres psql -U "$DB_SUPERUSER" -d "$DB_NAME" -Atc "
  select type || ' ' || status || ' ' || count(*) from jobs
  where status in ('pending', 'processing', 'failed') group by type, status" > "$work/db.open-jobs"
echo "dump $(du -h "$work/db.dump" | cut -f1), $(wc -l < "$work/db.counts") tables"
if [[ -s $work/db.open-jobs ]]; then
  echo "open jobs (the new host's worker runs them):"
  sed 's/^/  /' "$work/db.open-jobs"
fi

step "Elasticsearch: the indices that can't be rebuilt"
es() { docker compose exec -T elasticsearch curl -sf "localhost:9200/$1"; }
dump_index() { # index alias
  local index=$1 alias=$2 count lines type
  count=$(es "_cat/count/$index?h=count" | tr -d '[:space:]')
  for type in settings mapping data; do
    local file="/out/$index.$type.json" extra=()
    if [[ $type == data ]]; then
      file="$file.gz"
      extra=(--fsCompress --limit=5000)
    fi
    docker compose run --rm --no-deps -T -v "$work/es:/out:z" elasticdump \
      --input="http://elasticsearch:9200/$index" --output="$file" --type="$type" "${extra[@]}" \
      < /dev/null >> "$work/es/elasticdump.log" 2>&1 ||
      die "elasticdump failed for $index ($type); see $work/es/elasticdump.log"
  done
  lines=$(zcat "$work/es/$index.data.json.gz" | wc -l)
  if [[ $lines != "$count" ]]; then
    # With the app down nothing writes to these; live, assistant_logs may grow.
    $LIVE || die "$index: $count documents in Elasticsearch, $lines in the dump"
    echo "  $index: $count documents counted, $lines dumped (written to meanwhile)"
  fi
  echo "$index $alias $lines" >> "$work/es/indices"
  printf '  %-45s %-18s %s documents\n' "$index" "${alias/#-/}" "$lines"
}
for alias in "${STATIC_ALIASES[@]}"; do
  mapfile -t targets < <(es "_cat/aliases/$alias?h=index" | tr -d ' ' | sed '/^$/d')
  case ${#targets[@]} in
    0) echo "  alias $alias: none on this host, skipped" ;;
    1) dump_index "${targets[0]}" "$alias" ;;
    *) die "alias $alias points to several indices: ${targets[*]}" ;;
  esac
done
for index in "${STATIC_INDICES[@]}"; do
  if es "_cat/indices/$index?h=index" >/dev/null 2>&1; then
    dump_index "$index" -
  else
    echo "  index $index: none on this host, skipped"
  fi
done
rm -f "$work/es/elasticdump.log"

step "Kibana: saved objects (dashboards, visualisations, index patterns)"
if docker compose ps --status running --services | grep -x kibana >/dev/null; then
  docker compose exec -T kibana curl -sf -X POST \
    'localhost:5601/kibana/api/saved_objects/_export' \
    -H 'kbn-xsrf: true' -H 'Content-Type: application/json' \
    -d '{"type":["index-pattern","search","visualization","dashboard","lens","map","tag"],"includeReferencesDeep":true}' \
    > "$work/kibana.ndjson" || die "Kibana's saved-object export failed"
  echo "$(( $(wc -l < "$work/kibana.ndjson") - 1 )) objects"
else
  echo "Kibana isn't running: skipped"
fi

step "GeoServer: data_dir without the tile cache"
# GeoWebCache keeps its tiles in folders under gwc/; its settings
# (gwc/*.xml) come along, and the folders arrive empty.
tar -C geoserver -czf "$work/geoserver-data_dir.tar.gz" --exclude='data_dir/gwc/*/*' data_dir
echo "$(du -sh geoserver/data_dir | cut -f1) on disk, $(du -h "$work/geoserver-data_dir.tar.gz" | cut -f1) packed"

step "Config"
cp -p .env.sh "$work/config/"
if [[ -f nginx/htpasswd ]]; then
  mkdir -p "$work/config/nginx"
  cp -p nginx/htpasswd "$work/config/nginx/"
fi
if $WITH_CERTS; then
  mkdir -p "$work/config/certs"
  cp -p certs/server.crt certs/server.key "$work/config/certs/"
fi
(cd "$work/config" && find . -type f | sed 's|^\./|  |')

step "Bundle"
mf duration_seconds "$(( $(date +%s) - started ))"
(cd "$work" && find . -type f -print0 | sort -z | xargs -0 sha256sum) > "$work.sums"
mv "$work.sums" "$work/SHA256SUMS"
tar -C "$OUT" -cf "$work.tar" "$name"
owner=${SUDO_USER:-root}
chown "$owner": "$work.tar"
chmod 600 "$work.tar"
echo "$work.tar  $(du -h "$work.tar" | cut -f1)  owner $owner"
echo "sha256 $(sha256sum "$work.tar" | cut -d' ' -f1)"
echo "took $(( ($(date +%s) - started) / 60 )) min"

cat <<EOF

Next, from a machine that reaches both hosts (no copy is left in between):
  ssh <old-host> 'cat $work.tar' | ssh <new-host> 'cat > /data/transfer/$name.tar'
then on the new host:
  sudo bash /var/lipas/infra/host/migrate-import.sh /data/transfer/$name.tar
EOF
if $stopped; then
  echo
  echo "The app on this host stays down. To bring it back instead:"
  rollback
fi
