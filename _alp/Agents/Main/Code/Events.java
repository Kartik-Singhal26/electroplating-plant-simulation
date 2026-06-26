void monthlyTargetUpdate()
{/*ALCODESTART::1779550845315*/
// Daily cyclic event at 00:00. Four responsibilities, in order:
//
//   1. DAILY ROLLUP — snapshot pipesProducedToday/batchesProducedToday into
//      pipesYesterday/batchesYesterday, feed s_dailyProduction/s_dailyProductionWorkdays,
//      record cap-hit days, reset today's counters.
//
//   2. SCENARIO CONFIG — when the user's scenario parameter has changed
//      (or it's the first firing), apply f_loadScenarioConfig() which sets
//      dailyPipeCap + probSimple/T + probHQ from the scenario's preset.
//
//   3. MONTH ROLLOVER — when getMonth() differs from lastLoadedMonth, reload
//      the DB target (currentMonthlyBatchRate, platingStartDelayProb) and
//      re-pace the injector. Daily firing + lastLoadedMonth gate gives exactly
//      12 loads/year with no drift (works around TimeUnits.MONTH = ~30.44 d).
//
//   4. PLATING AVAILABILITY — on workdays (Mon-Sat) roll uniform() < platingAvailability
//      to decide today's status; toggle plating.capacity between 3 and 0 to
//      throttle the plant. Sunday is forced unavailable.

// --- 1. Daily rollup -----------------------------------------------------
s_dailyProduction.add( pipesProducedToday );
java.util.Calendar dowCal = java.util.Calendar.getInstance();
dowCal.setTime( date() );
// "Yesterday" = whatever day finished at this 00:00 boundary.
dowCal.add( java.util.Calendar.DATE, -1 );
if ( dowCal.get( java.util.Calendar.DAY_OF_WEEK ) != java.util.Calendar.SUNDAY ) {
    s_dailyProductionWorkdays.add( pipesProducedToday );
}
// 0.95×cap threshold catches the case where a final big-lot batch nudged
// today's total slightly above the cap before the injector blocked.
if ( pipesProducedToday >= 0.95 * dailyPipeCap ) {
    capHitDays++;
}
pipesYesterday       = pipesProducedToday;
batchesYesterday     = batchesProducedToday;
pipesProducedToday   = 0;
batchesProducedToday = 0;

// --- 1b. Daily truck dispatch rollup (verifies the 5pm-dispatch model) ---
// Yesterday's calendar day = the truck day we're closing out. dowCal already
// points to yesterday from above. Mon-Sat are dispatch days; Sun is OFF.
boolean wasDispatchDay = dowCal.get( java.util.Calendar.DAY_OF_WEEK ) != java.util.Calendar.SUNDAY;
if ( wasDispatchDay ) {
    if ( truck1LotsToday >= truckCapacity ) truck1FullDays++;
    if ( truck2LotsToday >= truckCapacity ) truck2FullDays++;
}
if ( debugTrace ) {
    traceln( String.format(
        "[truck] day=%s  chain1=%d  chain2=%d  buffer=%d  bufferMax=%d  total[1+2]=%d+%d",
        new java.text.SimpleDateFormat( "EEE yyyy-MM-dd" ).format( dowCal.getTime() ),
        truck1LotsToday, truck2LotsToday,
        factoryBuffer.size(), bufferMaxObserved,
        truck1LotsTotal, truck2LotsTotal ) );
}
truck1LotsToday = 0;
truck2LotsToday = 0;

// --- 2. Scenario config (re-apply on change or sim start) ----------------
// Skipped when running under MonteCarlo because f_applyMcScenario will set
// scenario + call f_loadScenarioConfig itself (and then layer the stressor).
if ( p_mcIteration <= 0 && !scenario.equals( lastLoadedScenario ) ) {
    f_loadScenarioConfig();
}

// --- 2b. MonteCarlo iteration overrides (apply once per iteration change) -
// Sets scenario, loads its preset, then applies the stressor. Guarded by
// lastLoadedMcIteration so the multiplicative stressors don't compound across
// the daily fires of monthlyTargetUpdate.
if ( p_mcIteration > 0 && p_mcIteration != lastLoadedMcIteration ) {
    f_applyMcScenario();
    lastLoadedMcIteration = p_mcIteration;
}

// --- 3. Month rollover ---------------------------------------------------
int currentMonth = getMonth() + 1;                  // 1 = Jan .. 12 = Dec
boolean firstFireOfRun = ( lastLoadedMonth == 0 );   // sentinel 0 → first fire
                                                     // (default init value; months are 1-12)
if ( currentMonth != lastLoadedMonth ) {
    lastLoadedMonth = currentMonth;
    f_loadMonthlyTargets();                         // refresh rate + delay prob
    sourceRateTick.restart( 0, SECOND );            // apply new rate immediately
}

// --- 3b. Schedule the runEndLogger event for Simulation experiment ------
// On the first fire only, schedule runEndLogger to fire just before the sim
// stop time. Only matters for Simulation (single-run); for MonteCarlo, the
// experiment's AfterSimulationRunCode handles end-of-run logging instead.
if ( firstFireOfRun && p_mcIteration <= 0 ) {
    double remaining = getEngine().getStopTime() - time();
    traceln( "[runLog] sim start detected, stopTime=" + getEngine().getStopTime()
           + " now=" + time() + " remaining=" + remaining );
    if ( remaining > 0 ) {
        runEndLogger.restart( Math.max( 0.0001, remaining - 0.001 ),
                              getEngine().getTimeUnit() );
        traceln( "[runLog] runEndLogger scheduled to fire near sim end" );
    }
}

// --- 4. Plating facility availability ------------------------------------
// Schedule: Mon-Sat work (Sunday OFF). On workdays roll uniform() < platingAvailability
// to decide today's status; toggle plating.capacity between 3 and 0.
java.util.Calendar today = java.util.Calendar.getInstance();
today.setTime( date() );
boolean isWorkDay = today.get( java.util.Calendar.DAY_OF_WEEK ) != java.util.Calendar.SUNDAY;
if ( isWorkDay ) {
    platingAvailableToday = uniform() < platingAvailability;
} else {
    platingAvailableToday = false;                  // Sunday always off
}
plating.set_capacity( platingAvailableToday ? 3 : 0 );
if ( platingAvailableToday ) platingDaysAvailable++;
else if ( isWorkDay )        platingDaysUnavailable++;   // only count workday outages
/*ALCODEEND*/}

void sourceRateTick()
{/*ALCODESTART::1779600100100*/
// Arrival injector — userControls dynamic event (never auto-fires).
// Kicked by monthlyTargetUpdate on month rollover; thereafter self-reschedules
// each fire via  self.restart(interArrivalRate, HOUR), where interArrivalRate
// is freshly sampled by f_setArrivalRate() as exponential(currentMonthlyBatchRate).
//
// Architecture: pure 24/7 Poisson process. Sampling continues uniformly across
// on- and off-hours; the work-hour gate is enforced HERE at inject-time. Since
// the expected count of an indicator-filtered Poisson process is λ × on_hours,
// setting λ = targetBatches / on_hours makes realised production match target.
//
// dailyPipeCap is set per-scenario by f_loadScenarioConfig (2k / 4k / 6k for
// Small / Base / Large) and gates the injector so realised peaks stay realistic.
if ( schedule.getValue() && pipesProducedToday < dailyPipeCap ) {
    factoryProduction.inject( 1 );
}
f_setArrivalRate();
self.restart( interArrivalRate, HOUR );
/*ALCODEEND*/}

void runEndLogger()
{/*ALCODESTART::1779996000500*/
// Fires once at simulation stop time (scheduled by monthlyTargetUpdate on its
// first daily fire). Logs and writes the run's data to db_outputs / db_parameters.
//
// Only meaningful for Simulation experiments. For MonteCarlo, this event is
// never scheduled (the schedule block in monthlyTargetUpdate skips it when
// p_mcIteration > 0), and MC's AfterSimulationRunCode handles logging instead.
traceln( "[runLog] runEndLogger FIRED at time=" + time() + " p_mcIteration=" + p_mcIteration );
if ( p_mcIteration <= 0 ) {
    f_logRun( "Simulation", 0, 0 );
    f_writeRunLogs();
}
/*ALCODEEND*/}

