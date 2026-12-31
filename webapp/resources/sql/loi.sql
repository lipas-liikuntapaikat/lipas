-- :name insert-loi-rev!
-- :command :insert
-- :result :raw
-- :doc Inserts a loi revision into loi table
INSERT INTO public.loi (
  event_date,
  id,
  status,
  document,
  author_id,
  loi_type
)
VALUES (
  :event_date ::timestamptz,
  :id ::uuid,
  :status,
  :document,
  :author_id ::uuid,
  :loi_type
);

-- :name get-latest-by-loi-type
-- :command :query
-- :result :many
-- :doc Returns latest revisions of lois by loi_type
SELECT *
FROM loi_current
WHERE loi_type = :loi_type

-- :name get-latest-by-status
-- :command :query
-- :result :many
-- :doc Returns latest revisions of lois by status
SELECT *
FROM loi_current
WHERE status = :status

-- :name get-latest
-- :command :query
-- :result :many
-- :doc Returns latest revisions of all lois
SELECT *
FROM loi_current

-- :name get-latest-by-ids
-- :command :query
-- :result :many
-- :doc Lists latest revisions of lois by ids
SELECT *
FROM loi_current
WHERE id IN (:v*:ids)

-- :name get-loi-revisions-dated-after
-- :command :query
-- :result :many
-- :doc Revisions of LOI :id dated after :event-date, one per event_date: the
-- one that wins at that date (newest created_at), the same choice loi_current
-- makes. Oldest event_date first.
SELECT DISTINCT ON (event_date) *
FROM public.loi
WHERE id = :id ::uuid
  AND event_date > :event_date ::timestamptz
ORDER BY event_date ASC, created_at DESC

-- :name get-current-loi-revisions
-- :command :query
-- :result :many
-- :doc What tells the current revision of each loi from its others
SELECT id, event_date, created_at
FROM loi_current
