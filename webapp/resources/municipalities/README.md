# Municipality boundaries

`kunta1000k_2026.geojson.gz` — Finnish municipalities on 1 January 2026,
1:1 000 000 generalization, from Statistics Finland (Tilastokeskus),
licensed [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

Used by `lipas.backend.municipalities` to give LOIs a municipality for search.
Each feature keeps only `city-code` (the municipality number as an integer, as
in `lipas.data.cities`) and `name` (Finnish); coordinates are WGS84, rounded to
six decimals.

## Refreshing after municipal mergers

1. Download the new year's layer (replace the year):

   ```
   curl -o kunta1000k.json "https://geo.stat.fi/geoserver/tilastointialueet/wfs?service=WFS&version=2.0.0&request=GetFeature&typeName=tilastointialueet:kunta1000k_2027&outputFormat=application/json&srsName=EPSG:4326"
   ```

2. Trim and compress it:

   ```
   python3 -I - <<'PY'
   import json, gzip
   d = json.load(open('kunta1000k.json'))
   def rnd(c):
       if isinstance(c[0], (int, float)): return [round(c[0], 6), round(c[1], 6)]
       return [rnd(x) for x in c]
   out = {"type": "FeatureCollection", "features": [
       {"type": "Feature",
        "properties": {"city-code": int(f["properties"]["kunta"]), "name": f["properties"]["nimi"]},
        "geometry": {"type": f["geometry"]["type"], "coordinates": rnd(f["geometry"]["coordinates"])}}
       for f in d["features"]]}
   with gzip.open('kunta1000k_2027.geojson.gz', 'wb', compresslevel=9) as g:
       g.write(json.dumps(out, separators=(',', ':')).encode())
   PY
   ```

3. Point `resource-path` in `lipas.backend.municipalities` at the new file,
   delete the old one, and check every code exists in `lipas.data.cities`
   (`lipas.backend.municipalities-test` does).
4. Reindex LOIs (`lipas.search-indexer/index-search-lois!`).
