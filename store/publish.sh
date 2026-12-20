#!/bin/sh
# Uploads a release to the Pebble appstore dashboard. Run `pebble login` first.
# On the first run this creates the listing; later runs add a release.
set -e
cd "$(dirname "$0")/../watch"
pebble publish \
  --description "$(cat ../store/description.txt)" \
  --source "https://github.com/gromanjakub/mapy-pebble" \
  --icon-small ../store/icon_small.png \
  --icon-large ../store/icon_large.png \
  --screenshots ../store/screenshots/*.png \
  "$@"
