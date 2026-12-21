package atc

/**
 * The simulation's behaviour version: a saved session, or one recorded in another tab, is rebuilt (by replaying its log)
 * only on the same version. Bump it for a change that alters what a replay produces (physics, spawns, scoring, parsing,
 * the data files); a UI, server or refactoring change leaves it alone. GoldenReplayTest fails when the behaviour changes
 * without a bump. BUILD_ID (the git SHA) is only for display and debugging.
 */
const val SIM_VERSION = 15
