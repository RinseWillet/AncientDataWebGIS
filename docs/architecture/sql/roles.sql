-- noinspection SqlDialectInspection
-- noinspection SqlNoDataSourceInspection
-- Database roles for the shared PostGIS database (webGIS_DB).
-- Object names match production; the local-dev seed names some sequences
-- differently (e.g. modernrefs_id_seq instead of modernref_id_seq).
-- Run as the superuser (root). Safe to re-run; it only adds grants.
-- Passwords are not set here: set them interactively with \password <role>.
--
--   webgis_client  the app (DB_USER): read/write on its own tables only,
--                  no TRUNCATE and no DDL. It owns nothing.
--   webgis_backup  pg_dump (POSTGRES_USER, used by DbBackupService and
--                  scripts/backup.sh): read-only access to all data,
--                  including tables added later.
--
-- Adding a table for the app: add it to the GRANTs below and to the GRANT
-- block in that table's own SQL file. A missing grant shows up as
-- "permission denied for table ..." in the backend log.

DO
$$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'webgis_client') THEN
        CREATE ROLE webgis_client LOGIN;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'webgis_backup') THEN
        CREATE ROLE webgis_backup LOGIN;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO webgis_client;

GRANT SELECT, INSERT, UPDATE, DELETE ON
    ancientrefs, ancientrefs_sites_mapping, arch_sites, backup_history, data_suggestions, eprefs,
    media_asset, modernrefs, modernrefs_roads_mapping, modernrefs_sites_mapping, raster_layer, roads, users
    TO webgis_client;

-- PostGIS metadata, needed for geometry handling
GRANT SELECT ON spatial_ref_sys, geometry_columns, geography_columns TO webgis_client;

GRANT USAGE ON SEQUENCE
    arch_sites_id_seq, backup_history_id_seq, data_suggestions_id_seq, media_asset_id_seq,
    modernref_id_seq, raster_layer_id_seq, users_id_seq
    TO webgis_client;

GRANT pg_read_all_data TO webgis_backup;
