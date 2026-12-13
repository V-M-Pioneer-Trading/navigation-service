CREATE TABLE IF NOT EXISTS waypoints (
    symbol        TEXT NOT NULL PRIMARY KEY,
    system_symbol TEXT NOT NULL,
    type          TEXT NOT NULL,
    x             INTEGER NOT NULL,
    y             INTEGER NOT NULL,
    raw_json      TEXT NOT NULL,
    fetched_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_waypoints_system_symbol ON waypoints(system_symbol);

CREATE TABLE IF NOT EXISTS markets (
    symbol        TEXT NOT NULL PRIMARY KEY,
    system_symbol TEXT NOT NULL,
    raw_json      TEXT NOT NULL,
    fetched_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_markets_system_symbol ON markets(system_symbol);

CREATE TABLE IF NOT EXISTS shipyards (
    symbol        TEXT NOT NULL PRIMARY KEY,
    system_symbol TEXT NOT NULL,
    raw_json      TEXT NOT NULL,
    fetched_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_shipyards_system_symbol ON shipyards(system_symbol);

-- Marks systems whose full waypoint listing has been walked and cached. Kept separate
-- from `waypoints` because a row there may come from a single-waypoint lookup, which
-- says nothing about whether the rest of the system is cached.
CREATE TABLE IF NOT EXISTS system_fetches (
    system_symbol TEXT NOT NULL PRIMARY KEY,
    fetched_at    TEXT NOT NULL
);

-- One row per system whose own record (type, position) has been read from the game. A
-- system can have a row here without a `system_fetches` row (seen only through a gate).
-- Positions never move, so a row is not refreshed except by an explicit refresh.
CREATE TABLE IF NOT EXISTS systems (
    symbol     TEXT NOT NULL PRIMARY KEY,
    type       TEXT NOT NULL,
    x          INTEGER NOT NULL,
    y          INTEGER NOT NULL,
    fetched_at TEXT NOT NULL
);

-- One row = one gate connection, read from the gate of `system_symbol`. Never mirrored:
-- the other end's connections are only what its own gate said. No foreign keys: sqlite-jdbc
-- does not enforce them.
CREATE TABLE IF NOT EXISTS system_connections (
    system_symbol    TEXT NOT NULL,
    connected_symbol TEXT NOT NULL,
    PRIMARY KEY (system_symbol, connected_symbol)
);
