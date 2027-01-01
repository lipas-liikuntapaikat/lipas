# Migrations and old data

LIPAS never loses its history: old versions of a site stay as they were saved.
`lipas.migrations.old-data-test` checks that database migrations respect that, and that
they cope with old rows. It is part of the backend tests, and new migrations are in it by
themselves.

It makes a database as it was in an earlier release, fills it with the made-up rows in
`rows/` and runs `lipas.migrate-db/migrate!`, which is what a deploy runs. After each
migration it compares every table, view and sequence with how they were before.

A migration that only adds indexes or the like, and copes with the rows, needs nothing here.
A new table or column needs rows. A migration that changes data needs a record of what it
changes. The test fails until they are there, and says what to do. Run it alone with

```bash
bb test-ns lipas.migrations.old-data-test
```

## When a migration changes data

The test shows what the migration did to the made-up rows. If that is what you meant, run

```bash
bb record-migration-changes
```

It writes `changes/<migration>.edn`. Read it: it is exactly what your reviewers see. Then
write the reason in it:

- `:why`: why this data may change.
- `:why-history-is-rewritten`: only if the migration changes or removes stored versions.
  Add a new version instead if you can.
- `:why-no-row-is-changed`: only if the migration looks like it changes existing rows but
  found none here. Add a row for it instead if you can.

`:version` says if a changed row was the `:current` version or an `:old` one. `:absent` means
that a key wasn't there, which is different from `nil`. Ids and times that are new on every
run are shown as `<new id 1>` and `<time of migration>`.

## When it asks for rows

The made-up rows must have something for every migration to meet:

- **A new table or column** needs rows. Otherwise the migrations after it would find nothing
  in it.
- **A migration that changes data** needs a row that it changes. Add one much like it that it
  should leave alone, too. Do so for each statement: if one of them changes something, the
  test doesn't notice that another found nothing.

`rows/<number>.edn` is put in right after migration `<number>`, so its rows have the shape
that the tables had then. To add to a table that exists already, use the first file,
`20260730100000-start.edn`, or the newest one if the rows need the newest shape. When you
change a file, the changes of other migrations may show the new rows too. Look through them
and record them again.

Make the rows awkward, the way old data is: missing keys and `nil`, empty and very long
values, an old version that differs from the current one, names that differ only by case or a
space, a number written as text, two versions of a site with the same `event_date`.

A new table that keeps versions is recognised by its columns if it looks like the others.
If it doesn't, add it to `history-tables` in `lipas.migrations.old-data`. If a table can't
have the rows that the test asks for, because it may only have one for example, add it to
`allowed-gaps` there.

**Make everything up.** This repository is public. Never copy rows, names or ids from a real
database. Give every row an id and its times, or the result will differ on every run. Use an
`event_date` from an earlier year: `sports_site_by_year` has one version for each year, so
the result would change at New Year.

## Numbers

Production runs a new migration after all the others, whatever its number is. This test runs
them by number. So a new migration needs a higher number than every other, or it would be
tested too early, on too few rows. `known-migrations.txt` has the numbers that production has
run, and the test fails if a new one is lower. Add the new numbers to it after a release.

## Where it starts

At the last migration of `prod-20260801-1516`, the oldest production release with a tag. It
doesn't have to move when new releases come, since new kinds of rows are added after the
migration they belong to.

One day an old migration may stop working because the code it uses has changed. It has been
released, so it won't run in production again, but new installations and the other tests
still run it. Give the migration its own copy of the old code. If you would rather leave it
out here, move the start past it: change `start` in `lipas.migrations.old-data`, rename the
first file of rows and give its rows the shape the tables had then, and remove the older
files in `changes/`.

## What it doesn't see

- Rows that nobody thought of. A migration that is right for these rows can still be wrong
  for others.
- A migration with a lower number than one that came after the newest in
  `known-migrations.txt`.
- Most changes to the schema that do harm only later, such as a trigger that deletes
  versions. It does notice triggers left switched off, and foreign keys that would remove
  versions along with a row of another table.
- How long a migration takes, or what it locks, with as much data as production has.
- `down` migrations, and the search index.
