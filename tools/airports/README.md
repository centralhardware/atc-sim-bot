# Airport data: how to add an airport

You write `nav/<ICAO>.json` from the official AIP; the scripts do the rest (Python 3 and curl, no packages):

    python3 fetch.py <ICAO> <lat> <lon> [coast]   # OpenStreetMap, OurAirports, Natural Earth -> work/ (not in git)
    python3 build.py <ICAO> <revision>            # -> work/<ICAO>.rows, taxiways, stands and coastline included
    python3 check.py <ICAO>                       # must end with "ERRORS 0"; fix each WARN or know its reason
    python3 show.py <ICAO>                        # prints the nav file for review
    python3 integrate.py <version> <ICAO> "<Name>" # adds V<version>__<ICAO>.rows and its migration class

`coast` is for airports within 30 NM of the sea. Take the next free migration version and a revision higher than any used
(the newest one per airport is served). A rows file may change only until it is deployed; after that, a correction needs a new version,
a higher revision, and a change to `ClickHouseHistoryTest`, which expects one `airports` row per airport. Add the airport to the repo README too.

`nav/` holds the source of V12 to V20. `nav/VHHH.json` was made back from the older V9 rows, so it lacks the published crsMag/distNm.
An OSM layout fetched later differs from the one the deployed rows were built from.

## nav.json
- icao, iata, city, approachCall, departureCall, towerCall (radio callsigns from AD 2.18), towerFreqs {runway: "118.2", "": default}, credit ("Navdata: <publisher> AIP <country>"), arp {lat, lon}
- magVar: degrees, east positive (AD 2.2). primaryTrack: TRUE track of the preferred landing direction.
- runways: both ends of every runway in use: id, lat, lon (landing threshold, displaced one if displaced), elevationFt, endLat, endLon, ldaM (published LDA or threshold-to-end metres, for the check), active (true = arrivals, preferred direction only), locLat, locLon (localiser antenna, AD 2.19), departureShare (preferred direction only, all shares sum to 1; an arrival runway may have a share too).
  The opposite direction: if its real use is the mirror image, its ends have active false and share 0 (the sim mirrors the flags to the reciprocals). If the AIP says otherwise (Dubai: arrivals 30L, but 12L; departures 30R, but 12R), give those ends their own active/departureShare, shares again summing to 1. You need STARs, SIDs and ILS for BOTH directions as used.
- closedRunways [{ref, line: [[lat,lon],[lat,lon]]}]: runways only drawn, not used. All runways in `runways` must be parallel: a crossing runway goes here (say so in _runwayUseNote).
- fixes: name, lat, lon (6 decimals), entry (true for STAR entry fixes), approximate (true if not from a published coordinate). Names unique, 2-5 letters then up to 3 digits (KEXAS, HH512, VKL; an unnamed point such as D10.5 gets a made-up name like UD105, with a note); only fixes that are used.
- stars: name ("ABBEY 4A": fix, one digit, one letter), runway (ONE runway; if the STAR serves several, split the STARs over the arrival runways by direction of entry), entry (= first fix, 30-99 NM from the ARP; cut earlier fixes), legs.
- sids: name, runway, legs (without the runway; last fix at or beyond ~25 NM).
- leg: fix, altFt, speedKt, and for the check crsMag and distNm as published for the leg INTO that fix (leave out for the first fix and for non-TF legs).
  STAR altitude = target: for a band take the lower limit. SID altitude = at-or-above minimum only; leave at-or-below ones out. Feet only (convert metres, round to 100). 
- approaches: exactly one "ILS <rwy>" per arrival runway and direction: name, runway, transitions {iaf: legs...}, final (legs from the IF; on the localiser, at or below the glide path), missed {altFt, fix, holdInbound, holdTurn "R"/"L"}.
  The last fix of every STAR must be a transition key or a fix in `final` of its runway's ILS. Where the real STAR ends in radar vectors, add a plausible link and say so in _approachNote.
  The sim flies this with no help: a plane entering at 15000 ft and 280 kt must be able to get down and slow to 180 kt by the IF, join the localiser at 45 degrees or less, with the IF 8-15 NM out. Turns over 120 degrees do not work.
- holds (optional): fix, inbound, turn, minutes, minAltFt, maxAltFt, maxKt.
- ALL bearings in nav.json except crsMag are TRUE (published magnetic + magVar): primaryTrack, holdInbound, holds[].inbound.
- airlines: 15-25 that really fly there (as of late 2026): icao, telephony (the real ICAO callsign), types, weight, routes {ICAO: weight}, numberRanges [[min,max,weight]], suffixShare. types only from types.json.
- airports: every route's airport: icao, iata, city, lat, lon (the checker compares with OurAirports). Cover all directions the airport really has traffic from.
- notes: _note, _starNote, _sidNote, _approachNote, _runwayUseNote, _trafficNote (and _holdNote): the source documents with edition/AIRAC date and URL, what was left out, and every simplification or simulator choice. Model them on an existing file. End _note with "Not for real navigation." English only.
- ground: airlineTerminals {airline ICAO: group, "_default": group}, standPattern (regex on OSM ref), standGroups [[regex, group]] or standGroupByTerminal true, terminalGroups [[regex on terminal name, group]], skipTerminals (regex), skipWays [osm ids], extraStands [{ref, lat, lon, terminal}] (published AD 2 stand coordinates, where OSM has few), runwayRefs {old OSM id: current id} (after a renumbering), maxTerminalNm (drop remote stands), note (which stands, what is estimated). Passenger stands only, 60-200 of them is plenty.

## Correctness of the geo data
- Coordinates come from the official AIP. Never from memory, and never invented to make a check pass. If a fix has no published coordinate, compute it from a published radial/distance or course/distance, set approximate true and say how in the notes.
- Give crsMag and distNm for every TF leg the AIP publishes them for; the checker recomputes each.
- Check the runway ends against OurAirports and OSM in the checker output; a large difference must have a reason (displaced threshold, renumbering, old third-party data).
- If the official AIP is unreachable, use the newest copy you can find, and state source and date in the notes. If even that fails, report what is missing instead of guessing.
- The last level of a STAR must not be below the first level of the approach it joins.
- The checker does not prove levels, speeds or which runway gets which procedure: review those against the charts.
