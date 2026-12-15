-- One database per service on one Postgres server (ADR 0008).
--
-- Separate databases, not schemas: a service's credentials and migrations can
-- then never reach another service's tables, and moving one service to its own
-- server later is a dump and restore, not an untangling. One server keeps the
-- laptop footprint small.
--
-- Runs once, when the data volume is first created. After changing it:
--   docker compose -f infra/docker-compose.yml down -v
CREATE DATABASE identity;
CREATE DATABASE listing;
CREATE DATABASE lead;
CREATE DATABASE engagement;
CREATE DATABASE monetization;
CREATE DATABASE analytics;
CREATE DATABASE notification;
