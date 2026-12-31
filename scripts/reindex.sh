#!/bin/bash

set -e

# Meant to be run from cron

cd /var/lipas
source .env.sh
# --no-deps: the stack is up (lipas.service); a job must never start,
# stop or recreate its services.
docker compose run --rm --no-deps backend-index-search --analytics
