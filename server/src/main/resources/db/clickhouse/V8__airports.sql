-- The airports the sim can be played at. Every load writes a new revision of an airport's rows, the atc_sim.airports row
-- last; readers take the newest revision there, so a half-written load is never seen and older revisions stay.
-- The rows come from the repeatable migration R__Airport_data. seq keeps the order of the lists: the sim's random
-- choices depend on it. "Not given" is 0 or ''.
-- Retry-safe. Needs only CREATE TABLE / INSERT / SELECT.

CREATE TABLE IF NOT EXISTS atc_sim.airports
(
    icao               LowCardinality(String),
    revision           UInt64, -- load time, unix milliseconds
    iata               String,
    city               String,
    approach_call      String,
    departure_call     String,
    tower_call         String,
    tower_freqs        Map(String, String), -- by runway; '' for the rest
    primary_track      Float64,
    credit             String,
    lat                Float64,
    lon                Float64,
    ground_attribution String,
    airline_terminals  Map(String, String),
    notes              Map(String, String), -- sources and simplifications
    loaded_at          DateTime('UTC') DEFAULT now()
)
ENGINE = MergeTree
ORDER BY (icao, revision);

CREATE TABLE IF NOT EXISTS atc_sim.airport_runways
(
    icao            LowCardinality(String),
    revision        UInt64,
    seq             UInt32,
    id              String,
    lat             Float64,
    lon             Float64,
    elevation_ft    Int32,
    end_lat         Float64,
    end_lon         Float64,
    active          Bool,
    loc_lat         Float64,
    loc_lon         Float64,
    departure_share Float64
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_fixes
(
    icao        LowCardinality(String),
    revision    UInt64,
    seq         UInt32,
    name        String,
    lat         Float64,
    lon         Float64,
    entry       Bool,
    approximate Bool
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_aircraft_types
(
    icao        LowCardinality(String),
    revision    UInt64,
    seq         UInt32,
    code        String,
    vmin        Int32,
    vmax        Int32,
    vapp        Int32,
    climb_fpm   Int32,
    descent_fpm Int32,
    heavy       Bool
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_airlines
(
    icao          LowCardinality(String),
    revision      UInt64,
    seq           UInt32,
    airline       String,
    telephony     String,
    types         Array(String),
    weight        Int32,
    routes        Map(String, Int32), -- airport ICAO -> relative weight
    number_ranges Array(Array(Int32)), -- [min, max, weight]
    suffix_share  Float64
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_destinations
(
    icao        LowCardinality(String),
    revision    UInt64,
    seq         UInt32,
    destination String,
    iata        String,
    city        String,
    lat         Float64,
    lon         Float64
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_procedures
(
    icao                LowCardinality(String),
    revision            UInt64,
    seq                 UInt32,
    kind                LowCardinality(String), -- star, sid, approach
    name                String,
    runway              String,
    entry               String, -- star
    legs                Array(Tuple(fix String, alt_ft Int32, speed_kt Int32)), -- of an approach: the final
    transitions         Map(String, Array(Tuple(fix String, alt_ft Int32, speed_kt Int32))), -- approach
    missed_alt_ft       Int32,
    missed_fix          String,
    missed_hold_inbound Float64,
    missed_hold_turn    String
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_holds
(
    icao       LowCardinality(String),
    revision   UInt64,
    seq        UInt32,
    fix        String,
    inbound    Float64,
    turn       String,
    minutes    Float64,
    min_alt_ft Int32,
    max_alt_ft Int32,
    max_kt     Int32
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_ground_nodes
(
    icao       LowCardinality(String),
    revision   UInt64,
    seq        UInt32,
    node       String,
    lat        Float64,
    lon        Float64,
    exit_order UInt32 -- runway exits, counted from 1
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_ground_edges
(
    icao     LowCardinality(String),
    revision UInt64,
    seq      UInt32,
    node_a   String,
    node_b   String,
    taxiway  LowCardinality(String)
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_stands
(
    icao         LowCardinality(String),
    revision     UInt64,
    seq          UInt32,
    ref          String,
    lat          Float64,
    lon          Float64,
    terminal     String,
    node         String,
    ref_inferred Bool
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);

CREATE TABLE IF NOT EXISTS atc_sim.airport_shapes
(
    icao       LowCardinality(String),
    revision   UInt64,
    seq        UInt32,
    kind       LowCardinality(String), -- runway, terminal, apron (lat, lon); coastline (NM east, north of the ARP)
    name       String,
    group_name String,
    points     Array(Array(Float64))
)
ENGINE = MergeTree
ORDER BY (icao, revision, seq);
