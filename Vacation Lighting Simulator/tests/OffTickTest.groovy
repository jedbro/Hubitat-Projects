/**
 * Off-tick scheduler tests for Vacation Lighting Simulator.
 *
 * Loads the app source with a fake Hubitat runtime (state, runIn, now, log, devices)
 * and drives offTick()/ensureOffTickScheduled() through a controllable clock.
 *
 * Usage: groovy OffTickTest.groovy <path-to-app.groovy>
 * Exits non-zero if any test fails.
 */

import org.codehaus.groovy.control.CompilerConfiguration

// ---------------------------------------------------------------------------
// Fake Hubitat runtime
// ---------------------------------------------------------------------------

class FakeDevice {
    String id
    String displayName
    int failOffTimes = 0      // how many off() calls throw before succeeding
    int offCalls = 0
    boolean isOff = false

    void off() {
        offCalls++
        if (failOffTimes > 0) {
            failOffTimes--
            throw new RuntimeException("simulated device failure for ${displayName}")
        }
        isOff = true
    }
}

class FakeLog {
    List<List> entries = []
    void trace(msg) { entries << ['trace', msg.toString()] }
    void debug(msg) { entries << ['debug', msg.toString()] }
    void info(msg)  { entries << ['info',  msg.toString()] }
    void warn(msg)  { entries << ['warn',  msg.toString()] }
    void error(msg) { entries << ['error', msg.toString()] }
    List<String> at(String level) { entries.findAll { it[0] == level }.collect { it[1] } }
}

abstract class HubitatAppStub extends Script {
    Map state = [:]
    Map settings = [:]
    List switches = []
    Boolean debugLogging = true
    FakeLog log = new FakeLog()

    // Start at real time: some app code uses new Date() instead of now()
    long clockMs = System.currentTimeMillis()
    Map<String, Long> jobs = [:]          // handler name -> fire time (ms)
    List<String> jobErrors = []

    long now() { clockMs }

    void runIn(Number seconds, String handler, Map opts = [:]) {
        // Hubitat default is overwrite:true; either way one pending job per handler here
        jobs[handler] = clockMs + (seconds as long) * 1000L
    }

    void unschedule(handler = null) {
        if (handler == null) { jobs.clear() }
        else { jobs.remove(handler instanceof String ? handler : handler.toString()) }
    }

    /** Advance the clock, firing due jobs in time order like the hub scheduler. */
    void advance(long ms) {
        long target = clockMs + ms
        while (true) {
            def due = jobs.findAll { k, v -> v <= target }.min { it.value }
            if (!due) break
            clockMs = Math.max(clockMs, due.value)
            jobs.remove(due.key)
            try {
                this."${due.key}"()
            } catch (Throwable t) {
                // Hubitat logs the error and the job is simply gone
                jobErrors << "${due.key}: ${t.message}"
            }
        }
        clockMs = target
    }

    def getProperty(String name) {
        try { return super.getProperty(name) }
        catch (MissingPropertyException e) { return null }  // unset preference inputs
    }
}

// ---------------------------------------------------------------------------
// Tiny test runner
// ---------------------------------------------------------------------------

String appPath = args ? args[0] : null
if (!appPath || !new File(appPath).exists()) {
    System.err.println "Usage: groovy OffTickTest.groovy <path-to-app.groovy>"
    System.exit(2)
}
String appSource = new File(appPath).getText('UTF-8')

def cfg = new CompilerConfiguration()
cfg.scriptBaseClass = HubitatAppStub.name
def shell = new GroovyShell(this.class.classLoader, new Binding(), cfg)
Class appClass = shell.parse(appSource, 'VacationLightingSimulator').class

def newApp = { -> appClass.getDeclaredConstructor().newInstance() }
def dev = { String id, String name -> new FakeDevice(id: id, displayName: name) }
long MIN = 60_000L

int passed = 0
List<String> failures = []

def test = { String name, Closure body ->
    try {
        body()
        passed++
        println "  PASS  ${name}"
    } catch (AssertionError | Exception e) {
        failures << name
        println "  FAIL  ${name}"
        println "        ${e.message?.readLines()?.first()}"
    }
}

println "Testing: ${appPath}"

// 1. Normal path ---------------------------------------------------------------
test("normal: queued light turns off at expiry and loop stops") {
    def app = newApp()
    def a = dev('1', 'Lamp A')
    app.switches = [a]
    app.state.lightSchedule = ['1': app.now() + 5 * MIN]
    app.ensureOffTickScheduled()
    assert app.jobs.containsKey('offTick') : "offTick not scheduled"

    app.advance(4 * MIN)
    assert !a.isOff : "turned off too early"
    app.advance(3 * MIN)
    assert a.isOff : "light never turned off"
    assert app.state.lightSchedule.isEmpty()
    assert app.state.offTickScheduled == false : "flag not cleared after queue empty"
    assert !app.jobs.containsKey('offTick') : "loop still scheduled with empty queue"
    assert app.jobErrors.isEmpty()
}

test("normal: scheduleLightOff() queues and turns off via the loop") {
    def app = newApp()
    def a = dev('1', 'Lamp A')
    app.switches = [a]
    app.settings = [:]
    app.state.lightSchedule = [:]
    app.scheduleLightOff(a)
    assert app.state.lightSchedule.containsKey('1')
    assert app.jobs.containsKey('offTick')
    app.advance(24 * 60 * MIN)
    assert a.isOff : "light queued by scheduleLightOff never turned off"
    assert app.state.lightSchedule.isEmpty()
}

// 2. The reported bug ---------------------------------------------------------
test("bug: flag stuck true with queued lights and no job -> recovers") {
    def app = newApp()
    def a = dev('1', 'Lamp A')
    app.switches = [a]
    app.state.offTickScheduled = true                      // stuck flag
    app.state.lightSchedule = ['1': app.now() - 10 * MIN]  // overdue
    // (no job in app.jobs, no heartbeat recorded)

    app.ensureOffTickScheduled()                           // e.g. next cycle queues a light
    assert app.jobs.containsKey('offTick') : "stuck flag: offTick was not rescheduled"
    app.advance(2 * MIN)
    assert a.isOff : "overdue light never turned off"
}

test("bug: stale heartbeat (last tick 10 min ago) -> restarts with warning") {
    def app = newApp()
    def a = dev('1', 'Lamp A')
    app.switches = [a]
    app.state.offTickScheduled = true
    app.state.lastOffTickAtMs = app.now() - 10 * MIN
    app.state.lightSchedule = ['1': app.now() + 1 * MIN]

    app.ensureOffTickScheduled()
    assert app.jobs.containsKey('offTick') : "stale loop was not restarted"
    assert app.log.at('warn').any { it.contains('stale') } : "no stale-heartbeat warning logged"
    app.advance(3 * MIN)
    assert a.isOff
}

// 3. Device failures ------------------------------------------------------------
test("failure: one device throwing does not stop the others or the loop") {
    def app = newApp()
    def bad = dev('1', 'Bad Lamp'); bad.failOffTimes = 1000
    def good = dev('2', 'Good Lamp')
    app.switches = [bad, good]
    app.state.lightSchedule = ['1': app.now() + 1 * MIN, '2': app.now() + 1 * MIN]
    app.ensureOffTickScheduled()

    app.advance(2 * MIN)
    assert good.isOff : "good device not turned off because another device threw"
    assert app.state.lightSchedule.containsKey('1') : "failed device should stay queued for retry"
    assert app.jobs.containsKey('offTick') : "loop died after device exception"
    assert app.jobErrors.isEmpty() : "exception escaped offTick: ${app.jobErrors}"
    assert app.log.at('warn').any { it.contains('Bad Lamp') } : "failure not logged"
}

test("failure: transient device error is retried and succeeds next tick") {
    def app = newApp()
    def flaky = dev('1', 'Flaky Lamp'); flaky.failOffTimes = 1
    app.switches = [flaky]
    app.state.lightSchedule = ['1': app.now() + 1 * MIN]
    app.ensureOffTickScheduled()

    app.advance(3 * MIN)
    assert flaky.isOff : "flaky device was not retried"
    assert flaky.offCalls == 2
    assert app.state.lightSchedule.isEmpty()
    assert app.state.offTickScheduled == false
    assert !app.jobs.containsKey('offTick')
}

test("failure: lights queued after a failure still turn off (no permanent breakage)") {
    def app = newApp()
    def bad = dev('1', 'Bad Lamp'); bad.failOffTimes = 1
    def later = dev('2', 'Later Lamp')
    app.switches = [bad, later]
    app.state.lightSchedule = ['1': app.now() + 1 * MIN]
    app.ensureOffTickScheduled()
    app.advance(2 * MIN)                                   // failure happens here

    def sched = app.state.lightSchedule ?: [:]
    sched['2'] = app.now() + 5 * MIN
    app.state.lightSchedule = sched
    app.ensureOffTickScheduled()                           // as the next cycle would
    app.advance(10 * MIN)
    assert later.isOff : "lights queued after a failure never turned off"
}

// 4. No regressions in the healthy path ----------------------------------------
test("healthy: queueing while loop runs does not warn or push the tick back") {
    def app = newApp()
    def a = dev('1', 'Lamp A'), b = dev('2', 'Lamp B')
    app.switches = [a, b]
    app.state.lightSchedule = ['1': app.now() + 30 * MIN]
    app.ensureOffTickScheduled()
    app.advance(90_000L)                                   // a tick has run
    long fireAt = app.jobs['offTick']

    def sched = app.state.lightSchedule
    sched['2'] = app.now() + 30 * MIN
    app.state.lightSchedule = sched
    app.ensureOffTickScheduled()
    assert app.jobs['offTick'] == fireAt : "healthy loop was rescheduled (tick pushed back)"
    assert app.log.at('warn').isEmpty() : "false stale warning: ${app.log.at('warn')}"
}

test("healthy: device removed from inputs is dropped from queue") {
    def app = newApp()
    app.switches = []                                      // device no longer selected
    app.state.lightSchedule = ['99': app.now() + 1 * MIN]
    app.ensureOffTickScheduled()
    app.advance(3 * MIN)
    assert app.state.lightSchedule.isEmpty()
    assert app.state.offTickScheduled == false
    assert !app.jobs.containsKey('offTick')
}

test("healthy: offTick with empty queue clears flag and stops") {
    def app = newApp()
    app.state.offTickScheduled = true
    app.state.lightSchedule = [:]
    app.offTick()
    assert app.state.offTickScheduled == false
    assert app.jobs.isEmpty()
}

println ""
println "${passed} passed, ${failures.size()} failed"
System.exit(failures ? 1 : 0)
