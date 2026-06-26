void initializeBatch(PipeBatch batch)
{/*ALCODESTART::1779531767216*/
// PipeBatch constructor — runs in factoryProduction.onAtExit for every inject(1).
//
// Terminology: throughout this model, the words "batch" (in code) and "lot"
// (in user-facing KPIs/labels) refer to the SAME thing: one PipeBatch agent
// carrying p_batchSize pipes. The PipeBatch class name is fixed; lot/batch
// names in counters are interchangeable.
//
//   1. Sample type   (Simple / T / Large) from probSimple, probT
//   2. Sample quality (Normal / HQ)        from probHQ
//   3. Sample lot size from per-type uniform [min..max], derive zinc cost
//      cost = (base[type] + (HQ ? premium : 0)) × lotSize
//   4. Tally plant-wide totals, per-(type,quality) tallies, per-month tallies
//   5. Append a "Produced" row to eventLog (uncapped — full audit trail)

// --- 1. Type ---
double r = uniform();
if ( r < probSimple ) {
    batch.p_batchType = "Simple";
} else if ( r < probSimple + probT ) {
    batch.p_batchType = "T";
} else {
    batch.p_batchType = "Large";
}

// --- 2. Quality ---
batch.p_quality = uniform() < probHQ ? "HQ" : "Normal";

// --- 3a. Lot size (pipes in this batch) ---
if ( batch.p_batchType.equals( "Simple" ) ) {
    batch.p_batchSize = (int) uniform( lotSimpleMin, lotSimpleMax );
} else if ( batch.p_batchType.equals( "T" ) ) {
    batch.p_batchSize = (int) uniform( lotTMin, lotTMax );
} else {
    batch.p_batchSize = (int) uniform( lotLargeMin, lotLargeMax );
}

// --- 3b. Zinc cost (₹) = (base + HQ premium) × pipes ---
double base;
if ( batch.p_batchType.equals( "Simple" ) ) {
    base = costSimpleBase;
} else if ( batch.p_batchType.equals( "T" ) ) {
    base = costTBase;
} else {
    base = costLargeBase;
}
double hqPremium = batch.p_quality.equals( "HQ" ) ? costHQPremium : 0.0;
batch.p_zincRequirement = ( base + hqPremium ) * batch.p_batchSize;
totalZincCost += batch.p_zincRequirement;

// --- 4a. Per-type production counters (KPIs) ---
if ( batch.p_batchType.equals( "Simple" ) ) {
    cntSimpleProd++;
} else if ( batch.p_batchType.equals( "T" ) ) {
    cntTProd++;
} else {
    cntLargeProd++;
}

// --- 4b. Per-(type,quality) tallies feeding f_printTotals ---
if ( prodByTQ  == null ) prodByTQ  = new LinkedHashMap<String, Integer>();
if ( pipesByTQ == null ) pipesByTQ = new LinkedHashMap<String, Integer>();
if ( costByTQ  == null ) costByTQ  = new LinkedHashMap<String, Double>();
String tqKey = batch.p_batchType + "|" + batch.p_quality;
prodByTQ.merge ( tqKey, 1,                       Integer::sum );
pipesByTQ.merge( tqKey, batch.p_batchSize,       Integer::sum );
costByTQ.merge ( tqKey, batch.p_zincRequirement, Double::sum  );
totalPipesProduced += batch.p_batchSize;

// Track peak in-flight (worst-moment unfinished work across the year).
// In-flight grows only here (at production); shrinks at travelBack.onExit
// when pipesReturned increments. Checking the max right after each grow is
// sufficient since the maximum can only be set at a grow event.
int curInFlight = totalPipesProduced - pipesReturned;
if ( curInFlight > peakInFlight ) peakInFlight = curInFlight;

// --- 5. Audit-trail event log ---
if ( eventLog == null ) eventLog = new LinkedList<String>();
eventLog.add( String.format( "%-16s %-11s %-7s %-7s %5d  %9.2f",
    new java.text.SimpleDateFormat( "EEE dd HH:mm" ).format( date() ),
    "Produced",
    batch.p_batchType,
    batch.p_quality,
    batch.p_batchSize,
    batch.p_zincRequirement ) );

// --- 4c. Per-month tallies (1=Jan..12=Dec) feeding f_printMonthly ---
int monthKey = getMonth() + 1;
if ( pipesByMonth    == null ) pipesByMonth    = new LinkedHashMap<Integer, Integer>();
if ( batchesByMonth  == null ) batchesByMonth  = new LinkedHashMap<Integer, Integer>();
if ( zincCostByMonth == null ) zincCostByMonth = new LinkedHashMap<Integer, Double>();
pipesByMonth.merge   ( monthKey, batch.p_batchSize,       Integer::sum );
batchesByMonth.merge ( monthKey, 1,                       Integer::sum );
zincCostByMonth.merge( monthKey, batch.p_zincRequirement, Double::sum  );

// --- 4d. Daily counters (running today's pipes + lots; monthlyTargetUpdate
//          fires at 00:00 each model day and snapshots these into pipesYesterday
//          / batchesYesterday for the daily TimePlot + Day-level KPIs, then
//          resets both counters) ---
pipesProducedToday   += batch.p_batchSize;
batchesProducedToday += 1;

// Verbose per-batch console trace (gated by debugTrace parameter)
if ( debugTrace ) {
    traceln( "[t=" + time() + "s | "
           + new java.text.SimpleDateFormat( "EEE yyyy-MM-dd HH:mm" ).format( date() )
           + "] PipeBatch produced:"
           + " type=" + batch.p_batchType
           + ", quality=" + batch.p_quality
           + ", size=" + batch.p_batchSize
           + ", zincCost=₹" + String.format( "%.2f", batch.p_zincRequirement ) );
    traceln("------");
}
/*ALCODEEND*/}

double f_getPlatingProcessTime(PipeBatch agent)
{/*ALCODESTART::1779532364764*/
// Total plating time (HOURS) for one PipeBatch — wired into plating.delayTime.
//
//   total = startupDelay  +  numLots × perLotTime
//
//   numLots    = ceil(batchSize / platingLot[type])
//   perLot     = triangular(min, mid, max), separate ranges for Normal vs HQ
//   startup    = with probability platingStartDelayProb,
//                triangular(min, max, max) — skewed toward longer delays
//                when a delay does occur (otherwise zero)
//
// Side effects: increments cntPlatingStarted; on delay, increments cntDelayed,
// updates s_startDelay statistic, and per-month delaysByMonth tally.

int lotSize;
if ( agent.p_batchType.equals( "Simple" ) ) {
    lotSize = platingLotSimple;
} else if ( agent.p_batchType.equals( "T" ) ) {
    lotSize = platingLotT;
} else {
    lotSize = platingLotLarge;
}
int numLots = (int) Math.ceil( (double) agent.p_batchSize / lotSize );

double perLot;
if ( agent.p_quality.equals( "HQ" ) ) {
    perLot = triangular( platingHQMin, ( platingHQMin + platingHQMax ) / 2.0, platingHQMax );
} else {
    perLot = triangular( platingNormalMin, ( platingNormalMin + platingNormalMax ) / 2.0, platingNormalMax );
}

double startupDelay = 0.0;
if ( uniform() < platingStartDelayProb ) {
    startupDelay = triangular( platingStartDelayMin, platingStartDelayMax, platingStartDelayMax );
    cntDelayed++;
    s_startDelay.add( startupDelay );
    if ( delaysByMonth == null ) delaysByMonth = new LinkedHashMap<Integer, Integer>();
    delaysByMonth.merge( getMonth() + 1, 1, Integer::sum );
}
cntPlatingStarted++;

return startupDelay + numLots * perLot;
/*ALCODEEND*/}

String f_printSummary()
{/*ALCODESTART::1779534408272*/
// Live event-log text for the dashboard.
// Header (timestamp, event count, cost totals) + one row per logged event
// (Produced / Dispatched / Returned). Full history retained — no cap.

StringBuilder sb = new StringBuilder();
sb.append( "Event log @ " );
sb.append( new java.text.SimpleDateFormat( "yyyy-MM-dd HH:mm" ).format( date() ) );
sb.append( "  (" );
sb.append( eventLog == null ? 0 : eventLog.size() );
sb.append( " events)\n" );
sb.append( String.format( "Zinc ₹%,.2f  |  Transport ₹%,.2f  |  Grand ₹%,.2f%n%n",
    totalZincCost, transportCost, totalZincCost + transportCost ) );
sb.append( String.format( "%-16s %-11s %-7s %-7s %5s  %9s%n",
    "Day Time", "Event", "Type", "Quality", "Size", "Cost ₹" ) );
sb.append( "------------------------------------------------------\n" );
if ( eventLog != null ) {
    for ( String row : eventLog ) {
        sb.append( row ).append( "\n" );
    }
}
return sb.toString();
/*ALCODEEND*/}

String f_printTotals()
{/*ALCODESTART::1779534408273*/
// Per-(type, quality) totals table for the dashboard.
// 3 rows (Simple / T / Large) × 6 status counts (Prd-N, Prd-HQ, Dsp-N, Dsp-HQ,
// Ret-N, Ret-HQ) + total pipes + zinc ₹. Plus a TOTAL row and a 3-line cost
// summary (zinc / transport / grand total).
// All source maps populated incrementally by initializeBatch /
// factoryBuffer.onExit / travelBack.onExit.

StringBuilder sb = new StringBuilder();
sb.append( "Totals by Type/Quality @ " );
sb.append( new java.text.SimpleDateFormat( "yyyy-MM-dd HH:mm" ).format( date() ) );
sb.append( "\n\n" );
sb.append( String.format( "%-7s | %5s %5s | %5s %5s | %5s %5s | %7s | %11s%n",
    "Type", "Prd-N", "Prd-HQ", "Dsp-N", "Dsp-HQ", "Ret-N", "Ret-HQ", "Pipes", "Zinc ₹" ) );
sb.append( "------------------------------------------------------------------------\n" );
int    totalPN = 0, totalPH = 0, totalDN = 0, totalDH = 0;
int    totalRN = 0, totalRH = 0, totalPipes = 0;
double totalCost = 0.0;
for ( String type : new String[]{ "Simple", "T", "Large" } ) {
    int pN = prodByTQ  == null ? 0 : prodByTQ.getOrDefault ( type + "|Normal", 0 );
    int pH = prodByTQ  == null ? 0 : prodByTQ.getOrDefault ( type + "|HQ",     0 );
    int dN = dispByTQ  == null ? 0 : dispByTQ.getOrDefault ( type + "|Normal", 0 );
    int dH = dispByTQ  == null ? 0 : dispByTQ.getOrDefault ( type + "|HQ",     0 );
    int rN = retByTQ   == null ? 0 : retByTQ.getOrDefault  ( type + "|Normal", 0 );
    int rH = retByTQ   == null ? 0 : retByTQ.getOrDefault  ( type + "|HQ",     0 );
    int pipesN = pipesByTQ == null ? 0 : pipesByTQ.getOrDefault( type + "|Normal", 0 );
    int pipesH = pipesByTQ == null ? 0 : pipesByTQ.getOrDefault( type + "|HQ",     0 );
    double costN = costByTQ == null ? 0.0 : costByTQ.getOrDefault( type + "|Normal", 0.0 );
    double costH = costByTQ == null ? 0.0 : costByTQ.getOrDefault( type + "|HQ",     0.0 );
    int    pipesRow = pipesN + pipesH;
    double costRow  = costN  + costH;
    sb.append( String.format( "%-7s | %5d %5d | %5d %5d | %5d %5d | %7d | %,11.2f%n",
        type, pN, pH, dN, dH, rN, rH, pipesRow, costRow ) );
    totalPN += pN; totalPH += pH; totalDN += dN; totalDH += dH;
    totalRN += rN; totalRH += rH; totalPipes += pipesRow; totalCost += costRow;
}
sb.append( "----------------------------------------------------------------------\n" );
sb.append( String.format( "%-7s | %5d %5d | %5d %5d | %5d %5d | %7d | %,11.2f%n",
    "Total", totalPN, totalPH, totalDN, totalDH, totalRN, totalRH, totalPipes, totalCost ) );
sb.append( "\nZinc cost      : ₹" );
sb.append( String.format( "%,.2f", totalCost ) );
sb.append( "\nTransport cost : ₹" );
sb.append( String.format( "%,.2f", transportCost ) );
sb.append( String.format( "  (@ ₹%,.2f / dispatch, return free)", costPerDispatch ) );
sb.append( "\nGRAND TOTAL    : ₹" );
sb.append( String.format( "%,.2f", totalCost + transportCost ) );
return sb.toString();
/*ALCODEEND*/}

String f_printMonthly()
{/*ALCODESTART::1779217000700*/
// 12-month rollup table for the dashboard.
// One row per calendar month with pipes, batches, zinc ₹, transport ₹,
// and plating delays, plus a TOTAL row. Sourced from the per-month tracking
// maps populated in initializeBatch (pipes/batches/zinc), factoryBuffer.onExit
// (transport), and f_getPlatingProcessTime (delays).

StringBuilder sb = new StringBuilder();
sb.append( "Monthly Summary @ " );
sb.append( new java.text.SimpleDateFormat( "yyyy-MM-dd HH:mm" ).format( date() ) );
sb.append( "\n\n" );
sb.append( String.format( "%-9s | %7s | %7s | %11s | %11s | %6s%n",
    "Month", "Pipes", "Batches", "Zinc ₹", "Transport ₹", "Delays" ) );
sb.append( "------------------------------------------------------------------\n" );

int totalPipes = 0;
int totalBatches = 0;
double totalZinc = 0.0;
double totalTransport = 0.0;
int totalDelays = 0;

String[] monthNames = { "January", "February", "March", "April", "May", "June",
                        "July", "August", "September", "October", "November", "December" };

for ( int m = 1; m <= 12; m++ ) {
    int    pipes     = pipesByMonth        == null ? 0   : pipesByMonth.getOrDefault       ( m, 0   );
    int    batches   = batchesByMonth      == null ? 0   : batchesByMonth.getOrDefault     ( m, 0   );
    double zinc      = zincCostByMonth     == null ? 0.0 : zincCostByMonth.getOrDefault    ( m, 0.0 );
    double transport = transportCostByMonth== null ? 0.0 : transportCostByMonth.getOrDefault( m, 0.0 );
    int    delays    = delaysByMonth       == null ? 0   : delaysByMonth.getOrDefault      ( m, 0   );
    sb.append( String.format( "%-9s | %7d | %7d | %,11.2f | %,11.2f | %6d%n",
        monthNames[m-1], pipes, batches, zinc, transport, delays ) );
    totalPipes += pipes; totalBatches += batches;
    totalZinc += zinc;   totalTransport += transport;
    totalDelays += delays;
}
sb.append( "------------------------------------------------------------------\n" );
sb.append( String.format( "%-9s | %7d | %7d | %,11.2f | %,11.2f | %6d%n",
    "TOTAL", totalPipes, totalBatches, totalZinc, totalTransport, totalDelays ) );
return sb.toString();
/*ALCODEEND*/}

void f_loadMonthlyTargets()
{/*ALCODESTART::1779216000200*/
// Load the current month's plan from db_annual_targets and recompute the
// arrival rate. Called by monthlyTargetUpdate on every detected calendar-
// month rollover.
//
// Effects:
//   • platingStartDelayProb   ← DB row's plating_delay_probability
//   • currentMonthlyBatchRate ← targetBatches / workHours  (batches per hour)
//       targetBatches = pipesTarget / avgPipesPerBatch
//       workHours     = #(Mon-Sat days in this month) × 8h, matching schedule
//   • f_setArrivalRate() — sample the next inter-arrival gap immediately
//
// LIKE 'Month%' query is tolerant to trailing CR/whitespace in DB MONTH col.

// --- Resolve current month name for the DB query ---
int monthNum = getMonth() + 1;                                 // 1=Jan..12=Dec
if ( monthNum < 1 || monthNum > 12 ) {                         // safety clamp
    monthNum = ( ( monthNum - 1 ) % 12 + 12 ) % 12 + 1;
}
Month month = Month.of( monthNum );
String fullMonth = month.getDisplayName( TextStyle.FULL, Locale.ENGLISH );

// --- DB lookup: filter by (month, scenario). LIKE 'Month%' tolerates trailing
//     whitespace from CSV imports; scenario is matched exactly. ---
Integer pipesTarget = selectFrom( db_annual_targets )
    .where( db_annual_targets.month.like( fullMonth + "%" )
        .and( db_annual_targets.scenario.eq( scenario ) ) )
    .firstResult( db_annual_targets.total_pipe_target );

Double dbDelayProb = selectFrom( db_annual_targets )
    .where( db_annual_targets.month.like( fullMonth + "%" )
        .and( db_annual_targets.scenario.eq( scenario ) ) )
    .firstResult( db_annual_targets.plating_delay_probability );

if ( dbDelayProb != null ) {
    platingStartDelayProb = dbDelayProb;
} else {
    // Loud failure rather than silent stale-value reuse (the prior bug that
    // made Dec inherit Nov's 0.55 prob and emit 54% delays vs configured 20%).
    traceln( "WARNING: no plating_delay_probability row for '" + fullMonth
           + "' / scenario='" + scenario + "' — platingStartDelayProb left at "
           + platingStartDelayProb );
}

if ( pipesTarget == null || pipesTarget == 0 ) {
    currentMonthlyBatchRate = 0.0;
    if ( debugTrace ) traceln( "[" + fullMonth + " / " + scenario
        + "] No target found in db_annual_targets" );
    return;
}

// --- Avg pipes/batch, weighted by current type-mix probabilities ---
double avgPipes =
      probSimple                       * (lotSimpleMin + lotSimpleMax) / 2.0
    + probT                            * (lotTMin      + lotTMax     ) / 2.0
    + (1.0 - probSimple - probT)       * (lotLargeMin  + lotLargeMax ) / 2.0;
if ( avgPipes <= 0 ) {
    currentMonthlyBatchRate = 0.0;
    return;
}

// --- Work-hours this month — schedule is Mon-Sat 10am-6pm, so we exclude
//     SUNDAY (the off day in the new Mon-Sat schedule). Calendar uses 0-based month index. ---
int year = getYear();
java.util.Calendar c = new java.util.GregorianCalendar( year, monthNum - 1, 1 );
int daysInMonth = c.getActualMaximum( java.util.Calendar.DAY_OF_MONTH );
int workdays = 0;
for ( int d = 1; d <= daysInMonth; d++ ) {
    c.set( java.util.Calendar.DAY_OF_MONTH, d );
    if ( c.get( java.util.Calendar.DAY_OF_WEEK ) != java.util.Calendar.SUNDAY ) {
        workdays++;
    }
}
double workHours = workdays * 8.0;
double targetBatches = pipesTarget / avgPipes;

// Pure 24/7 Poisson at rate λ, with sourceRateTick gating injects to on-hours.
// Expected counted injects = λ × on_hours, so setting λ = targetBatches /
// on_hours makes realised production track the target by construction.
currentMonthlyBatchRate = targetBatches / workHours;

f_setArrivalRate();
if ( debugTrace ) {
    traceln( String.format(
        "[%s] pipes=%d  avgPipes=%.2f  targetBatches=%.2f  workdays=%d  rate=%.4f /h  delayProb=%.2f",
        fullMonth, pipesTarget, avgPipes, targetBatches, workdays,
        currentMonthlyBatchRate, platingStartDelayProb ) );
}
/*ALCODEEND*/}

String f_printParams()
{/*ALCODESTART::1779534408274*/
// Input-parameter snapshot text for the dashboard — read-only view of every
// configurable knob in one place: type & quality mix, lot ranges, zinc costs,
// plating lot sizes & times, startup delay settings, transport cost, buffer.

StringBuilder sb = new StringBuilder();
sb.append( "=== Input Parameters ===\n\n" );

sb.append( "Scenario:\n" );
sb.append( String.format( "  scenario        : %s  (filter applied to db_annual_targets)%n%n", scenario ) );

sb.append( "Pipe-type mix:\n" );
sb.append( String.format( "  P(Simple) : %5.0f%%%n", probSimple * 100 ) );
sb.append( String.format( "  P(T)      : %5.0f%%%n", probT * 100 ) );
sb.append( String.format( "  P(Large)  : %5.0f%%%n", ( 1.0 - probSimple - probT ) * 100 ) );

sb.append( "\nQuality mix:\n" );
sb.append( String.format( "  P(HQ)     : %5.0f%%%n", probHQ * 100 ) );
sb.append( String.format( "  P(Normal) : %5.0f%%%n", ( 1.0 - probHQ ) * 100 ) );

sb.append( "\nLot sizes (pipes per batch):\n" );
sb.append( String.format( "  Simple : %4d - %4d%n", lotSimpleMin, lotSimpleMax ) );
sb.append( String.format( "  T      : %4d - %4d%n", lotTMin,      lotTMax      ) );
sb.append( String.format( "  Large  : %4d - %4d%n", lotLargeMin,  lotLargeMax  ) );

sb.append( "\nZinc cost per pipe (₹):\n" );
sb.append( String.format( "  Simple base : %5.2f%n", costSimpleBase ) );
sb.append( String.format( "  T      base : %5.2f%n", costTBase      ) );
sb.append( String.format( "  Large  base : %5.2f%n", costLargeBase  ) );
sb.append( String.format( "  HQ premium  : +%4.2f%n", costHQPremium ) );

sb.append( "\nPlating lot size (pipes per run):\n" );
sb.append( String.format( "  Simple : %d%n", platingLotSimple ) );
sb.append( String.format( "  T      : %d%n", platingLotT      ) );
sb.append( String.format( "  Large  : %d%n", platingLotLarge  ) );

sb.append( "\nPlating time per lot (hours):\n" );
sb.append( String.format( "  Normal : %.2f - %.2f%n", platingNormalMin, platingNormalMax ) );
sb.append( String.format( "  HQ     : %.2f - %.2f%n", platingHQMin,     platingHQMax     ) );
sb.append( "  (total = ceil(batchSize / lot) * per-lot time + startup delay)\n" );
sb.append( "  Plating capacity : 3 PipeBatches in parallel\n" );

sb.append( "\nPlating startup delay:\n" );
sb.append( String.format( "  Probability   : %.2f  (%.0f%% of batches)%n", platingStartDelayProb, platingStartDelayProb * 100 ) );
sb.append( String.format( "  Duration range: %.2f - %.2f h  (triangular peak at max)%n", platingStartDelayMin, platingStartDelayMax ) );

sb.append( "\nTransport:\n" );
sb.append( String.format( "  costPerDispatch : ₹%,.2f  (return free)%n", costPerDispatch ) );

sb.append( "\nBuffer:\n" );
sb.append( String.format( "  bufferCapacity  : %d%n", bufferCapacity ) );

sb.append( "\nDaily production cap:\n" );
sb.append( String.format( "  dailyPipeCap    : %,d pipes/day  (injector pauses once today's pipes ≥ cap)%n", dailyPipeCap ) );

sb.append( "\nPlating facility availability:\n" );
sb.append( String.format( "  platingAvailability : %.0f%% target  (Sunday always OFF; Mon-Sat rolled daily)", platingAvailability * 100 ) );
return sb.toString();
/*ALCODEEND*/}

void f_setArrivalRate()
{/*ALCODESTART::1779555314268*/
// Sample the next inter-arrival gap (HOURS) into interArrivalRate.
// Called from f_loadMonthlyTargets (one-shot at month start) and from
// sourceRateTick after every fire (continuous re-sampling).
//
// Pure 24/7 Poisson sampling — no schedule check here. The work-hour gate
// lives in sourceRateTick (inject-time gating). AnyLogic's exponential(λ)
// returns mean = 1/λ, so passing the rate directly yields hours.
//
// Falls back to 24 h when no monthly rate is loaded (sleeps quietly until
// monthlyTargetUpdate kicks the chain again on the next month rollover).

if ( currentMonthlyBatchRate > 0 ) {
    interArrivalRate = exponential( currentMonthlyBatchRate );
} else {
    interArrivalRate = 24.0;
}
if ( debugTrace ) traceln( "interArrivalRate = " + interArrivalRate + " h" );
/*ALCODEEND*/}

double f_hoursUntilNextDispatch()
{/*ALCODESTART::1779997000300*/
// Hours from NOW until the next outbound dispatch slot.
// Dispatches happen ONCE PER DAY at dispatchHour (default 17:00) on workdays.
// Sunday is OFF, so a Sat-evening batch waits for Mon 5pm (not Sun).
//
// Used by travelToPlant.delayTime + travelToPlant1.delayTime to batch up the
// day's accumulated lots into the 5pm truck. Combined with travelToPlant
// capacity = truckCapacity (= 4 lots/truck), excess batches stay queued in
// factoryBuffer waiting for slots in the next outbound trucks.
//
// Returns 0.0 if now is exactly at a dispatch instant on a workday (rare in
// practice since arrivals are continuous-Poisson). Otherwise positive.

java.util.Calendar now = java.util.Calendar.getInstance();
now.setTime( date() );
int dow = now.get( java.util.Calendar.DAY_OF_WEEK );          // SUN=1 .. SAT=7
double hod = now.get( java.util.Calendar.HOUR_OF_DAY )
           + now.get( java.util.Calendar.MINUTE )      / 60.0
           + now.get( java.util.Calendar.SECOND )      / 3600.0;

boolean isWorkdayToday = ( dow != java.util.Calendar.SUNDAY );
if ( isWorkdayToday && hod < dispatchHour ) {
    // Today's truck hasn't left yet — wait until today's dispatchHour.
    return dispatchHour - hod;
}

// Today's truck is gone (or today is Sunday). Walk forward to the next workday's
// dispatchHour. If today is Sat past dispatch, skip Sun → go to Mon (+1 day skip).
double hoursToMidnight = 24.0 - hod;
int daysSkipped = 0;
if ( dow == java.util.Calendar.SATURDAY ) daysSkipped = 1;     // skip Sun
return hoursToMidnight + daysSkipped * 24.0 + dispatchHour;
/*ALCODEEND*/}

double f_hoursUntilNextWorkStart()
{/*ALCODESTART::1779700100100*/
// Hours from NOW until the schedule's next on-transition (10:00 on the next
// Mon-Sat workday). Returns 0 when already in work hours.
//
// Schedule pattern: Mon-Sat 10:00-18:00 (Sunday off). So:
//   • Before 10:00 on a workday → wait until today 10:00
//   • After  18:00 on a workday → wait until tomorrow 10:00
//   • After  18:00 on Friday    → skip Sat, wait until Sun 10:00  (40 h)
//   • Any time on Sunday        → wait until Mon 10:00
//
// Used by travelToPlant.delayTime and travelBack.delayTime to defer transit
// start until the next work-day morning when an agent arrives off-hours.

java.util.Calendar c = java.util.Calendar.getInstance();
c.setTime( date() );
int dow    = c.get( java.util.Calendar.DAY_OF_WEEK );        // SUN=1 .. SAT=7
int hour   = c.get( java.util.Calendar.HOUR_OF_DAY );
int minute = c.get( java.util.Calendar.MINUTE );
int second = c.get( java.util.Calendar.SECOND );
double curr = hour + minute / 60.0 + second / 3600.0;        // hours into the day

if ( dow == java.util.Calendar.SUNDAY ) {
    return ( 24.0 - curr ) + 10.0;
}
if ( curr < 10.0 ) return 10.0 - curr;
if ( curr < 18.0 ) return 0.0;
if ( dow == java.util.Calendar.FRIDAY ) {
    return ( 24.0 - curr ) + 24.0 + 10.0;
}
return ( 24.0 - curr ) + 10.0;
/*ALCODEEND*/}

String f_printDailyStats()
{/*ALCODESTART::1779900200400*/
// Live daily-production statistics text for the dashboard.
//
// Reports two parallel views over all elapsed model days so far:
//   • All days       — includes Sundays (off, contribute zeros) → answers
//                      "average pipes per calendar day".
//   • Workdays only  — Mon-Sat only → answers "average pipes per active
//                      production day" (the metric a plant manager cares about).
//
// Both stats are fed by monthlyTargetUpdate's daily rollup. Today is not yet
// included (still accumulating in pipesProducedToday); it joins the stats on
// the next 00:00 rollup.

StringBuilder sb = new StringBuilder();
sb.append( "Daily Production Stats @ " );
sb.append( new java.text.SimpleDateFormat( "yyyy-MM-dd HH:mm" ).format( date() ) );
sb.append( "\n\n" );
sb.append( String.format( "%-20s | %8s | %8s | %8s | %10s | %6s%n",
    "Series", "Mean", "Min", "Max", "StdDev", "Days" ) );
sb.append( "----------------------------------------------------------------------\n" );

if ( s_dailyProduction.count() > 0 ) {
    sb.append( String.format( "%-20s | %,8.0f | %,8.0f | %,8.0f | %,10.2f | %6d%n",
        "All days",
        s_dailyProduction.mean(),
        s_dailyProduction.min(),
        s_dailyProduction.max(),
        s_dailyProduction.deviation(),
        s_dailyProduction.count() ) );
} else {
    sb.append( String.format( "%-20s | %8s | %8s | %8s | %10s | %6s%n",
        "All days", "—", "—", "—", "—", "0" ) );
}

if ( s_dailyProductionWorkdays.count() > 0 ) {
    sb.append( String.format( "%-20s | %,8.0f | %,8.0f | %,8.0f | %,10.2f | %6d%n",
        "Workdays (Mon-Sat)",
        s_dailyProductionWorkdays.mean(),
        s_dailyProductionWorkdays.min(),
        s_dailyProductionWorkdays.max(),
        s_dailyProductionWorkdays.deviation(),
        s_dailyProductionWorkdays.count() ) );
} else {
    sb.append( String.format( "%-20s | %8s | %8s | %8s | %10s | %6s%n",
        "Workdays (Mon-Sat)", "—", "—", "—", "—", "0" ) );
}

sb.append( "\nToday so far : " );
sb.append( String.format( "%,d / %,d pipes  (cap)", pipesProducedToday, dailyPipeCap ) );

int capDays = capHitDays;
int allDays = s_dailyProduction.count();
sb.append( "\nCap-hit days : " );
if ( allDays > 0 ) {
    sb.append( String.format( "%d / %d  (%.1f%% of elapsed days at or near %,d cap)",
        capDays, allDays, 100.0 * capDays / allDays, dailyPipeCap ) );
} else {
    sb.append( "—" );
}
return sb.toString();
/*ALCODEEND*/}

void f_loadScenarioConfig()
{/*ALCODESTART::1779960000300*/
// Applies per-scenario presets to the run-level parameters that don't live
// in the db_annual_targets table (which only holds month × scenario rows).
//
// Called from monthlyTargetUpdate at sim start AND whenever the scenario
// parameter is changed mid-run (tracked via lastLoadedScenario). Note that
// these are AnyLogic Parameters — assignments here override the UI default.
//
// Tune values below to match each scenario's intent. The seed assumes:
//   SMALL = low-volume + simpler mix (less HQ);
//   LARGE = high-volume + more HQ premium demand;
//   BASE  = the original calibration.

if ( scenario.equals( "Small" ) ) {
    dailyPipeCap   = 2000;        // ~half the Base cap (matches smaller plan)
    probSimple     = 0.85;        // less variety in low-demand run
    probT          = 0.05;
    // probLarge derived = 1 - 0.85 - 0.05 = 0.10
    probHQ         = 0.03;        // less HQ-quality demand
    truckCapacity  = 4;           // ~3,300 pipes/truck at Small mix avg lot ~825
} else if ( scenario.equals( "Large" ) ) {
    dailyPipeCap   = 7000;        // ~1.5× Base cap to absorb stretched peaks
    probSimple     = 0.60;        // more diverse mix at higher volume
    probT          = 0.20;
    // probLarge derived = 1 - 0.60 - 0.20 = 0.20
    probHQ         = 0.20;        // higher premium-quality demand
    truckCapacity  = 6;           // up to ~4,000 pipes/truck at Large mix avg lot ~680
} else {
    // "Base" (and any unknown scenario falls back here)
    dailyPipeCap   = 4000;
    probSimple     = 0.75;
    probT          = 0.10;
    truckCapacity  = 4;           // ~3,000 pipes/truck at Base mix avg lot ~770
    // probLarge derived = 0.15
    probHQ       = 0.05;
}

lastLoadedScenario = scenario;

// Apply scenario's truckCapacity to BOTH outbound transit blocks at runtime.
// Delay.capacity is bound to the truckCapacity expression at design time, but
// Delay block reads it once on initialization; set_capacity() forces re-read.
travelToPlant.set_capacity ( truckCapacity );
travelToPlant1.set_capacity( truckCapacity );

if ( debugTrace ) {
    traceln( String.format(
        "[Scenario: %s] dailyPipeCap=%d  probSimple=%.2f  probT=%.2f  probHQ=%.2f  truckCapacity=%d",
        scenario, dailyPipeCap, probSimple, probT, probHQ, truckCapacity ) );
}
/*ALCODEEND*/}

void f_applyMcScenario()
{/*ALCODESTART::1779995000200*/
// MonteCarlo per-iteration overrides — driven by p_mcIteration (1..9).
// 3 stressors x 3 demand scenarios = 9 iterations; 10 reps each => 90 runs.
//
//   iter   scenario   stressor
//   ----   --------   ---------------------------------
//   1..3   Base       Baseline / Premium-Heavy / Plating Pressure
//   4..6   Small      Baseline / Premium-Heavy / Plating Pressure
//   7..9   Large      Baseline / Premium-Heavy / Plating Pressure
//
// "Plating Pressure" combines BOTH plating-side stressors (lower availability
// AND longer plating times) so cycle time visibly diverges from baseline. The
// earlier split into two near-identical stressors barely moved the needle on
// pipes-returned because the sim window drains queues by year-end.
//
// Called from monthlyTargetUpdate ONLY when p_mcIteration changes from
// lastLoadedMcIteration — see Events.java for the guard.

if ( p_mcIteration <= 0 ) return;

int stressorIdx = ( ( p_mcIteration - 1 ) % 3 ) + 1;     // 1..3 within a scenario
int scenarioIdx = ( ( p_mcIteration - 1 ) / 3 ) + 1;     // 1=Base, 2=Small, 3=Large

// --- 1. Scenario preset (Base / Small / Large) ---------------------------
switch ( scenarioIdx ) {
    case 1: scenario = "Base";  break;
    case 2: scenario = "Small"; break;
    case 3: scenario = "Large"; break;
}
f_loadScenarioConfig();                  // applies dailyPipeCap + mix from scenario

// --- 2. Stressor (absolute overrides on top, idempotent) -----------------
switch ( stressorIdx ) {
    case 1:                              // Baseline — no stressor
        break;
    case 2:                              // Premium-Heavy Mix (RELATIVE shift on
                                         // scenario preset, so Large baseline at
                                         // probHQ=0.20 still gets a real bump):
        probHQ     = Math.min( 0.95, probHQ     + 0.15 );   // +15pp HQ
        probSimple = Math.max( 0.05, probSimple - 0.20 );   // -20pp Simple
        // probT unchanged; probLarge derived = 1 - probSimple - probT
        break;
    case 3:                              // Plating Pressure (lower avail + longer times)
        platingAvailability = 0.60;      // was 0.80 (other customers eat capacity)
        platingNormalMin    = 3.0;       // was 2.0  (+50%)
        platingNormalMax    = 4.5;       // was 3.0  (+50%)
        platingHQMin        = 6.0;       // was 4.0  (+50%)
        platingHQMax        = 7.5;       // was 5.0  (+50%)
        break;
}

if ( debugTrace ) {
    traceln( "[MC] iter=" + p_mcIteration + " -> " + f_describeMcScenario() );
}
/*ALCODEEND*/}

String f_describeMcScenario()
{/*ALCODESTART::1779995000300*/
// Human-readable "<Scenario> · <Stressor>" label for the current iteration.
if ( p_mcIteration <= 0 ) return "No MC override (single run)";

int stressorIdx = ( ( p_mcIteration - 1 ) % 3 ) + 1;
int scenarioIdx = ( ( p_mcIteration - 1 ) / 3 ) + 1;

String scen;
switch ( scenarioIdx ) {
    case 1:  scen = "Base";  break;
    case 2:  scen = "Small"; break;
    case 3:  scen = "Large"; break;
    default: scen = "?";     break;
}
String stress;
switch ( stressorIdx ) {
    case 1:  stress = "Baseline";                                            break;
    case 2:  stress = "Premium-Heavy Mix (+15pp HQ, +20pp Large)";                          break;
    case 3:  stress = "Plating Pressure (avail=60%, plating times +50%)";    break;
    default: stress = "?";                                                   break;
}
return scen + " - " + stress;
/*ALCODEEND*/}

void f_logRun(String expType,int iter,int rep)
{/*ALCODESTART::1779996000300*/
// Build SQL INSERT statements for the current run's outputs + parameters,
// queue them into the static Main.outputRows / Main.paramRows lists.
// NEVER touches the database directly -- that happens once at experiment end
// via f_writeRunLogs(), which is called by:
//   - MonteCarlo: AfterSimulationRunCode when (iter==9 && rep==10)
//   - Simulation: runEndLogger event body (scheduled at sim stop time)
//
// The static lists persist across Main destruction between MC reps, so 90
// replications can be accumulated and bulk-written in one batch.

if ( outputRows == null ) outputRows = new ArrayList<String>();
if ( paramRows  == null ) paramRows  = new ArrayList<String>();

// On the FIRST row of a new experiment run, clear any leftover SQL queued
// from a previous run within the same JVM session (re-runs from IDE button).
if ( iter <= 1 && rep <= 1 ) {
    outputRows.clear();
    paramRows.clear();
}

// --- Common metadata ---
String runId  = expType + "_" + iter + "_" + rep;
String tsIso  = new java.text.SimpleDateFormat( "yyyy-MM-dd HH:mm:ss" ).format( new java.util.Date() );
String label  = f_describeMcScenario();

// SQL-safe single-quote escape (doubles up any embedded apostrophes).
String labelQ = label    == null ? "NULL" : "'" + label.replace( "'", "''" ) + "'";
String scenQ  = scenario == null ? "NULL" : "'" + scenario.replace( "'", "''" ) + "'";
String expQ   = "'" + expType + "'";
String runIdQ = "'" + runId   + "'";
String tsQ    = "'" + tsIso   + "'";

// --- Derived KPIs ---
int    cycleCount       = s_cycleTime.count();
double cycleMeanH       = cycleCount > 0 ? s_cycleTime.mean()      / 3600.0 : 0.0;
double cycleMinH        = cycleCount > 0 ? s_cycleTime.min()       / 3600.0 : 0.0;
double cycleMaxH        = cycleCount > 0 ? s_cycleTime.max()       / 3600.0 : 0.0;
double cycleStdH        = cycleCount > 0 ? s_cycleTime.deviation() / 3600.0 : 0.0;
double dispatchWaitMeanH= s_dispatchWait.count() > 0 ? s_dispatchWait.mean() / 3600.0 : 0.0;
double returnWaitMeanH  = s_returnWait.count()   > 0 ? s_returnWait.mean()   / 3600.0 : 0.0;
double delayRatePct     = cntPlatingStarted > 0 ? ( 100.0 * cntDelayed / cntPlatingStarted ) : 0.0;
double peakInFlightPct  = totalPipesProduced > 0 ? ( 100.0 * peakInFlight / totalPipesProduced ) : 0.0;
int    peakDayPipes     = s_dailyProduction.count() > 0 ? (int) s_dailyProduction.max() : 0;
double totalCost        = totalZincCost + transportCost;

// --- OUTPUT INSERT ---
// Column order MUST match the DB_OUTPUTS table schema.
String outSql = String.format( java.util.Locale.US,
    "INSERT INTO db_outputs (experiment, run_id, iteration, replication, timestamp_iso, " +
    "scenario_label, scenario, p_mc_iteration, " +
    "pipes_produced, pipes_returned, peak_in_flight, peak_in_flight_pct, " +
    "total_zinc_cost, transport_cost, total_cost, " +
    "cycle_mean_h, cycle_min_h, cycle_max_h, cycle_std_h, " +
    "plating_started, plating_delayed, delay_rate_pct, " +
    "plating_days_avail, plating_days_unavail, cap_hit_days, " +
    "dispatch_wait_mean_h, return_wait_mean_h, peak_day_pipes, " +
    "truck1_total, truck2_total, truck1_full_days, truck2_full_days, buffer_peak) VALUES " +
    "(%s, %s, %d, %d, %s, %s, %s, %d, " +
    "%d, %d, %d, %.4f, " +
    "%.2f, %.2f, %.2f, " +
    "%.4f, %.4f, %.4f, %.4f, " +
    "%d, %d, %.4f, " +
    "%d, %d, %d, " +
    "%.4f, %.4f, %d, " +
    "%d, %d, %d, %d, %d)",
    expQ, runIdQ, iter, rep, tsQ, labelQ, scenQ, p_mcIteration,
    totalPipesProduced, pipesReturned, peakInFlight, peakInFlightPct,
    totalZincCost, transportCost, totalCost,
    cycleMeanH, cycleMinH, cycleMaxH, cycleStdH,
    cntPlatingStarted, cntDelayed, delayRatePct,
    platingDaysAvailable, platingDaysUnavailable, capHitDays,
    dispatchWaitMeanH, returnWaitMeanH, peakDayPipes,
    truck1LotsTotal, truck2LotsTotal, truck1FullDays, truck2FullDays, bufferMaxObserved );
outputRows.add( outSql );

// --- PARAMETER INSERT ---
String paramSql = String.format( java.util.Locale.US,
    "INSERT INTO db_parameters (experiment, run_id, iteration, replication, timestamp_iso, " +
    "scenario_label, scenario_param, p_mc_iteration, " +
    "daily_pipe_cap, plating_availability, travel_time, cost_per_dispatch, buffer_capacity, " +
    "prob_simple, prob_t, prob_hq, " +
    "lot_simple_min, lot_simple_max, lot_t_min, lot_t_max, lot_large_min, lot_large_max, " +
    "cost_simple_base, cost_t_base, cost_large_base, cost_hq_premium, " +
    "plating_normal_min, plating_normal_max, plating_hq_min, plating_hq_max, " +
    "plating_start_delay_min, plating_start_delay_max, " +
    "plating_lot_simple, plating_lot_t, plating_lot_large) VALUES " +
    "(%s, %s, %d, %d, %s, %s, %s, %d, " +
    "%d, %.4f, %.2f, %.2f, %d, " +
    "%.4f, %.4f, %.4f, " +
    "%d, %d, %d, %d, %d, %d, " +
    "%.2f, %.2f, %.2f, %.2f, " +
    "%.2f, %.2f, %.2f, %.2f, " +
    "%.2f, %.2f, " +
    "%d, %d, %d)",
    expQ, runIdQ, iter, rep, tsQ, labelQ, scenQ, p_mcIteration,
    dailyPipeCap, platingAvailability, travelTime, (double) costPerDispatch, bufferCapacity,
    probSimple, probT, probHQ,
    lotSimpleMin, lotSimpleMax, lotTMin, lotTMax, lotLargeMin, lotLargeMax,
    costSimpleBase, costTBase, costLargeBase, costHQPremium,
    platingNormalMin, platingNormalMax, platingHQMin, platingHQMax,
    platingStartDelayMin, platingStartDelayMax,
    platingLotSimple, platingLotT, platingLotLarge );
paramRows.add( paramSql );

if ( debugTrace ) {
    traceln( "[runLog] queued SQL row: " + runId + "  (total queued: " + outputRows.size() + ")" );
}
/*ALCODEEND*/}

void f_writeRunLogs()
{/*ALCODESTART::1779996000400*/
// Flush queued INSERTs to the HSQLDB tables db_outputs and db_parameters.
// Called once at experiment end:
//   - MonteCarlo: from AfterSimulationRunCode when (iter==9 && rep==10)
//   - Simulation: from runEndLogger event body (scheduled at sim stop)
//
// Strategy: raw JDBC via getEngine().getModelDatabase().getConnection().
// The earlier executeStatement(sql) call DOES NOT EXIST in AnyLogic's API --
// caused a silent compile failure. Standard java.sql.Statement.executeUpdate
// works reliably for DDL/DML on the project's built-in HSQLDB.
//
// Step 1: DELETE all rows from both tables (clear-on-new-experiment semantics).
// Step 2: Execute each queued INSERT in order, reusing one Statement object.

int nOut = outputRows == null ? 0 : outputRows.size();
int nPar = paramRows  == null ? 0 : paramRows.size();
traceln( "[runLog] f_writeRunLogs starting -- queued: " + nOut + " output rows, " + nPar + " param rows" );

if ( nOut == 0 && nPar == 0 ) {
    traceln( "[runLog] nothing to write (no queued rows). Was f_logRun ever called?" );
    return;
}

java.sql.Connection conn   = null;
java.sql.Statement  stmt   = null;
int okOut = 0, okPar = 0;
try {
    conn = getEngine().getModelDatabase().getConnection();
    stmt = conn.createStatement();

    // --- Step 1: clear tables ---
    stmt.executeUpdate( "DELETE FROM db_outputs" );
    stmt.executeUpdate( "DELETE FROM db_parameters" );

    // --- Step 2: bulk insert ---
    if ( outputRows != null ) {
        for ( String sql : outputRows ) {
            stmt.executeUpdate( sql );
            okOut++;
        }
    }
    if ( paramRows != null ) {
        for ( String sql : paramRows ) {
            stmt.executeUpdate( sql );
            okPar++;
        }
    }
    traceln( "[runLog] wrote " + okOut + " row(s) to db_outputs and " + okPar + " row(s) to db_parameters" );

} catch ( Exception e ) {
    traceln( "[runLog] DB ERROR after " + okOut + "/" + nOut + " outputs, "
           + okPar + "/" + nPar + " params: " + e.getMessage() );
    e.printStackTrace();
} finally {
    try { if ( stmt != null ) stmt.close(); } catch ( Exception ignored ) {}
    // Note: do NOT close conn -- it is the shared project DB connection.
}
/*ALCODEEND*/}

static String f_mcStatusText(int curIter,int curRep,int doneIters)
{/*ALCODESTART::1779995000500*/
// Live status renderer for the MonteCarlo experiment UI.
// Bound to a Text widget TextCode; re-evaluated each iteration boundary.
// Reads from Main.mcStats (populated by AfterSimulationRunCode):
//   key   = iteration index (1..9)
//   value = double[]{ count, sumPipes, sumZinc, sumCycleH, sumTravel, sumDelayPct }
//
// Layout: table, one row per iteration. Shows the 5 KPIs the user cares about:
//   Pipes RETURNED, Zinc cost, Travel cost, Cycle time, Delay rate.
//
// IMPORTANT: no backslash-u sequences ANYWHERE in this method (even in comments).
// Java lexer pre-processes those and AnyLogic auto-format can mangle them.
// Use RUPEE constant (built via char cast) for the rupee symbol.

int N_STRESSORS = 3;
int N_SCENARIOS = 3;
int TOTAL_ITERS = N_STRESSORS * N_SCENARIOS;     // 9
int REPS_PER    = 10;
int TOTAL_RUNS  = TOTAL_ITERS * REPS_PER;        // 90

String RUPEE = String.valueOf( (char) 0x20b9 );  // unicode 20b9 -> rupee glyph

String[] scenarios = { "Base ", "Small", "Large" };
String[] stressors = { "Baseline    ", "Premium-Heavy", "Plating Press" };

int runsDone = doneIters * REPS_PER;
if ( curIter > doneIters ) runsDone += Math.max( 0, curRep - 1 );
double pct = TOTAL_RUNS > 0 ? 100.0 * runsDone / TOTAL_RUNS : 0.0;

StringBuilder sb = new StringBuilder();
sb.append( String.format( "ITERATION PROGRESS   (%d / %d runs, %.0f%%)", runsDone, TOTAL_RUNS, pct ) );
sb.append( "\n" );

if ( curIter > 0 && curIter <= TOTAL_ITERS ) {
    int cs = ( ( curIter - 1 ) % N_STRESSORS );
    int cn = ( ( curIter - 1 ) / N_STRESSORS );
    sb.append( String.format( "Currently: %s - %s  (rep %d/%d)",
        scenarios[cn].trim(), stressors[cs].trim(), curRep, REPS_PER ) );
    sb.append( "\n\n" );
} else if ( doneIters >= TOTAL_ITERS ) {
    sb.append( String.format( "[Done] All %d iterations complete - see Iterations table for 95%% CI", TOTAL_ITERS ) );
    sb.append( "\n\n" );
} else {
    sb.append( "\n" );
}

// --- Table header ---
sb.append( String.format( "%-3s %-22s %7s %9s %9s %8s %7s", " #", "Scenario - Stressor", "Pipes", "Zinc", "Travel", "Cycle", "PeakIF" ) );
sb.append( "\n" );
sb.append( String.format( "%-3s %-22s %7s %9s %9s %8s %7s", "  ", "",                    "",      "("+RUPEE+"M)", "("+RUPEE+"K)", "(hrs)", "(%)" ) );
sb.append( "\n" );
sb.append( "--- ---------------------- ------- --------- --------- -------- -------" );
sb.append( "\n" );

// --- Body: 9 rows ---
for ( int i = 1; i <= TOTAL_ITERS; i++ ) {
    int s = ( i - 1 ) / N_STRESSORS;          // scenario index
    int t = ( i - 1 ) % N_STRESSORS;          // stressor index
    String label = scenarios[s].trim() + " - " + stressors[t].trim();

    String pipesC, zincC, travelC, cycleC, delayC;

    if ( i <= doneIters && mcStats != null && mcStats.containsKey( i ) ) {
        double[] a = mcStats.get( i );
        if ( a[0] > 0 ) {
            double meanP = a[1] / a[0];
            double meanZ = a[2] / a[0];
            double meanC = a[3] / a[0];
            double meanT = a.length > 4 ? a[4] / a[0] : 0.0;
            double meanD = a.length > 5 ? a[5] / a[0] : 0.0;

            // pipes
            if      ( meanP >= 1.0e6 ) pipesC = String.format( "%.2fM", meanP / 1.0e6 );
            else if ( meanP >= 1.0e3 ) pipesC = String.format( "%.0fK",  meanP / 1.0e3 );
            else                       pipesC = String.format( "%.0f",   meanP );
            // zinc cost in millions
            zincC   = RUPEE + String.format( "%.2fM", meanZ / 1.0e6 );
            // travel cost in thousands
            travelC = RUPEE + String.format( "%.0fK",  meanT / 1.0e3 );
            // cycle hours
            cycleC  = String.format( "%.1f", meanC );
            // delay rate %
            delayC  = String.format( "%.1f", meanD );
        } else {
            pipesC = zincC = travelC = cycleC = delayC = "OK";
        }
    } else if ( i == curIter && curRep > 0 ) {
        pipesC = String.format( "> %d/%d", curRep, REPS_PER );
        zincC = travelC = cycleC = delayC = "";
    } else {
        pipesC = ".";
        zincC = travelC = cycleC = delayC = "";
    }

    sb.append( String.format( "%2d. %-22s %7s %9s %9s %8s %7s", i, label, pipesC, zincC, travelC, cycleC, delayC ) );
    sb.append( "\n" );
}

sb.append( "\n" );
sb.append( "Pipes = mean pipes RETURNED (completed full Source->Sink loop)." );
sb.append( "\n" );
sb.append( "Cycle = mean cycle hours; PeakIF = max queue depth as % of produced (peak during year)." );
sb.append( "\n" );
sb.append( "Costs: zinc in " + RUPEE + "M, travel in " + RUPEE + "K. Full per-rep KPIs in console." );

return sb.toString();
/*ALCODEEND*/}

