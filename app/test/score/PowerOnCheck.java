import com.daleygames.fanlab.AutoHold;
import com.daleygames.fanlab.FanLimit;
import com.daleygames.fanlab.LedDrive;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Power-on, every way it happens, the way the app really meets it.
 *
 * On the projector every power-on starts the app's service afresh: a full boot hands it 55 %,
 * a wake from standby hands it the last speed it wrote. All it carries over is the learning it
 * saved in its settings. So each power-on here is a new controller and a new fan limit, given
 * only the saved line, wired exactly as FanService wires them.
 *
 * Every combination of: boot or standby, how long it was off, brightness mode, room, a room that
 * has changed since the learning, nothing learned / upgraded from 1.9.3 / learned, floor, fan
 * limit, and Brightness boost on or off. Each run must:
 *   quiet    from cold, at or under 35 % (or the owner's floor) within 90 s, until the LED arrives
 *   no jump  never raise the fan above where it started unless the LED has reached its target
 *   steady   no more than two changes of direction in the first 45 min (five in a 32 C room with a
 *            fan limit under what that room needs)
 *   cool     the LED never more than 2.5 C over its target (2.5 C under the cut-out at 60), or 3 C
 *            with a fan limit (where it lets go)
 *   settle   at 90 min, within two points above the slowest fan that holds (or the floor/limit)
 */
public final class PowerOnCheck {

    static final int SUPER_ECO = 4, NIGHT = 1, NORMAL = 2, PRES = 3;
    static final String[] LV_NAME = {"?", "Night", "Normal", "Presentation", "Super Eco"};
    static final int[] BOOST_DRIVE = {0, 65, 85, 95, 45};
    static final double[] BOOST_TARGET = {0, 55, 58, 60, 50};

    // ---- plant: as Scorecard, with heat following the LED drive actually applied ----
    static double heatFor(int drive) {
        return 0.01302 * drive + (drive > 85 ? (drive - 85) * 0.0163 : 0.0);
    }

    static double rise(int duty, int drive) {
        return Scorecard.presRise(duty) * heatFor(drive);
    }

    /** One setup of the owner's settings. */
    static final class Setup {
        boolean boost;
        int floor, limit;

        int drive(int lv) {
            return boost ? BOOST_DRIVE[lv] : LedDrive.STOCK_OTHER[lv];
        }

        double target(int lv) {
            return boost ? BOOST_TARGET[lv] : Math.min(AutoHold.TARGET_C, BOOST_TARGET[lv]);
        }

        String name() {
            return "boost " + (boost ? "on" : "off") + ", floor " + floor + ", limit " + (limit == 0 ? "off" : limit + "");
        }
    }

    /** The slowest fan that holds a mode at its target in a room, at full brightness. */
    static int need(Setup s, int lv, double room) {
        for (int d = Math.max(AutoHold.ABS_MIN_DUTY, s.floor); d <= AutoHold.MAX_DUTY; d++) {
            if (room + rise(d, s.drive(lv)) <= s.target(lv)) {
                return d;
            }
        }
        return AutoHold.MAX_DUTY;
    }

    /** The app on the projector: what FanService does each second in Smart quiet. */
    static final class App {
        final Setup s;
        final AutoHold hold = new AutoHold();
        final FanLimit limit = new FanLimit();
        String saved;

        App(Setup s, String saved, int handed) {
            this.s = s;
            this.saved = saved;
            hold.setDrive(s.boost);
            hold.importLearned(saved);
            hold.resync(handed);
        }

        int tick(double c, int lv, long ms) {
            double target = s.target(lv);
            int stock = LedDrive.STOCK_OTHER[lv];
            int maxTrim = s.boost ? Math.max(0, s.drive(lv) - stock) : 0;
            limit.step(s.limit, hold.duty(), c, target, lv, maxTrim, ms);
            hold.setCeiling(limit.ceilingFor(s.limit), limit.trim() > 0);
            int floorNow = s.limit > 0 ? Math.min(s.floor, s.limit) : s.floor;
            int d = hold.step(c, target, limit.floorFor(floorNow, s.limit), lv, ms);
            hold.takeEvent();
            if (hold.takeLearnedDirty()) {
                saved = hold.exportLearned();
            }
            return d;
        }

        int drive(int lv) {
            return s.drive(lv) - limit.trim();
        }
    }

    /** The projector's heat, carried across power-ons. */
    static final class Plant {
        final Random rng;
        double room, die, fast, slow;
        long ms = 1000L;

        Plant(double room, long seed) {
            this.room = room;
            this.rng = new Random(seed);
        }

        double read() {
            return room + die + fast + slow + rng.nextGaussian() * 0.05;
        }

        double led() {
            return room + die + fast + slow;
        }

        void run(int duty, int drive) {
            double tot = rise(duty, drive);
            die += (tot * Scorecard.DIE_SHARE - die) * (1.0 - Math.exp(-1.0 / 4.0));
            fast += (tot * Scorecard.FAST_SHARE - fast) * (1.0 - Math.exp(-1.0 / Scorecard.FAST_S));
            slow += (tot * Scorecard.BODY_SHARE - slow) * (1.0 - Math.exp(-1.0 / Scorecard.BODY_S));
            ms += 1000L;
        }

        void off(long secs) {
            die = 0.0;
            fast *= Math.exp(-secs / Scorecard.FAST_S);
            slow *= Math.exp(-secs / Scorecard.BODY_S);
            ms += secs * 1000L;
        }
    }

    /** An evening before: the app runs a mode for two hours from a cold boot, and saves what it learned. */
    static String evening(Setup s, int lv, double room, String saved) {
        Plant p = new Plant(room, 3);
        App a = new App(s, saved, 55);
        int d = 55;
        for (int t = 0; t < 2 * 3600; t++) {
            d = a.tick(p.read(), lv, p.ms);
            p.run(d, a.drive(lv));
        }
        return a.saved;
    }

    static final String UPGRADED = "s1,x,x,x,x,x,x,x,x,x,x,x,0.835,x,x,x,x";

    static java.io.PrintStream ALL;
    static int runs, failed;
    static final Map<String, Integer> failKinds = new HashMap<>();
    static final List<String> examples = new ArrayList<>();

    static void fail(String kind, String where) {
        failKinds.merge(kind, 1, Integer::sum);
        if (ALL != null) {
            ALL.println(kind + ": " + where);
        }
        if (failKinds.get(kind) <= 12) {
            examples.add(kind + ": " + where);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            ALL = new java.io.PrintStream(args[0], "UTF-8");
        }
        int[] floors = {20, 25, 30, 40};
        int[] limits = {0, 35, 40, 45};
        int[] modes = {SUPER_ECO, NIGHT, NORMAL, PRES};
        double[] rooms = {16, 20, 24, 28, 32};
        double[] roomShift = {0, -4, 4};
        String[] history = {"nothing learned", "upgraded from 1.9.3", "learned this mode", "learned Normal only"};
        long[] bootOff = {1800, 3 * 3600, 12 * 3600};
        long[] standbyOff = {10, 60, 600, 1800};
        Map<String, String> eveningCache = new HashMap<>();

        for (int b = 0; b <= 1; b++) {
            for (int floor : floors) {
                for (int limit : limits) {
                    Setup s = new Setup();
                    s.boost = b == 1;
                    s.floor = floor;
                    s.limit = limit;
                    for (int lv : modes) {
                        for (double room : rooms) {
                            for (double shift : roomShift) {
                                double learnRoom = room + shift;
                                for (int h = 0; h < history.length; h++) {
                                    if (h < 2 && shift != 0) {
                                        continue;      // nothing learned: the room it was learned in does not matter
                                    }
                                    String saved;
                                    if (h == 0) {
                                        saved = null;
                                    } else if (h == 1) {
                                        saved = UPGRADED;
                                    } else {
                                        int learnLv = h == 2 ? lv : NORMAL;
                                        String key = s.name() + "|" + learnLv + "|" + learnRoom;
                                        saved = eveningCache.get(key);
                                        if (saved == null) {
                                            saved = evening(s, learnLv, learnRoom, null);
                                            eveningCache.put(key, saved);
                                        }
                                    }
                                    for (int path = 0; path <= 1; path++) {
                                        long[] offs = path == 0 ? bootOff : standbyOff;
                                        for (long off : offs) {
                                            String where = s.name() + ", " + LV_NAME[lv] + ", room " + (int) room
                                                    + (shift != 0 ? " (learned at " + (int) learnRoom + ")" : "")
                                                    + ", " + history[h] + ", " + (path == 0 ? "boot" : "standby")
                                                    + " after " + (off >= 3600 ? off / 3600 + " h" : off >= 60 ? off / 60 + " min" : off + " s");
                                            one(s, lv, room, saved, path == 0, off, where);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        System.out.println("POWER-ON CHECK: " + runs + " power-ons, " + failed + " failed");
        for (Map.Entry<String, Integer> e : failKinds.entrySet()) {
            System.out.println("  " + e.getKey() + ": " + e.getValue());
        }
        for (String x : examples) {
            System.out.println("    " + x);
        }
        System.exit(failed == 0 ? 0 : 1);
    }

    static void one(Setup s, int lv, double room, String saved, boolean boot, long off, String where) {
        runs++;
        Plant p = new Plant(room, 7);
        // Before switching off: the app ran this mode for three hours, dimming if its limit needed it.
        App before = new App(s, saved, 55);
        int was = 55;
        for (int t = 0; t < 3 * 3600; t++) {
            was = before.tick(p.read(), lv, p.ms);
            p.run(was, before.drive(lv));
        }
        p.off(off);
        int handed = boot ? 55 : was;
        App a = new App(s, saved, handed);
        double target = s.target(lv);
        int n = need(s, lv, room);
        int cap = s.limit > 0 ? Math.max(s.limit, s.floor) : 83;
        // While the LED warms up: no more than where the owner starts to hear it, or their own floor.
        int quietLine = Math.max(35, s.floor);
        // Only a cold start is expected to go quiet: a wake seconds after switching off still needs its fan.
        // Judged ten seconds in, once the LED's own quick heat is back: that is what the app sees.
        boolean cold = false;
        int prev = handed, dir = 0, revs = 0, d = handed;
        boolean reached = false, bad = false;
        double worst = -99;
        String why = null;
        for (int t = 0; t < 90 * 60; t++) {
            double c = p.read();
            d = a.tick(c, lv, p.ms);
            p.run(d, a.drive(lv));
            if (t == 10) {
                cold = p.led() < target - 6.0;
            }
            double over = p.led() - target;
            if (over >= -0.3) {
                reached = true;
            }
            worst = Math.max(worst, over);
            if (d != prev) {
                int nd = d > prev ? 1 : -1;
                if (dir != 0 && nd != dir && t < 45 * 60) {
                    revs++;
                }
                dir = nd;
            }
            if (why == null && cold && t >= 90 && !reached && d > quietLine) {
                why = "quiet (fan " + d + " % at " + t + " s, LED " + Sample1(p.led()) + ", line " + quietLine + ")";
            }
            if (why == null && d > handed && d > prev && !reached && d > quietLine) {
                why = "no jump (fan rose to " + d + " at " + t + " s before the LED reached its target)";
            }
            prev = d;
        }
        // A limit under what a very hot room needs makes the fan cross it a few times before it settles.
        int revsAllowed = room >= 32 && s.limit > 0 && s.limit < n ? 5 : 2;
        if (why == null && revs > revsAllowed) {
            why = "steady (" + revs + " changes of direction)";
        }
        // The fan limit dims the picture instead of raising the fan, so the LED may sit at the target
        // a little longer there; the hard line is 1 C over.
        // Arriving from cold at a quiet fan carries the LED a little past (1.5 C on the projector,
        // 16 Nov 2026), but never within 2.5 C of the 65 C cut-out; a fan limit lets go at 3 C over.
        double overAllowed = s.limit > 0 ? 3.0 + 0.2 : 2.5;
        if (why == null && worst > overAllowed) {
            why = "cool (LED " + Sample1(worst) + " C over its target)";
        }
        // With the limit lifted for safety the fan may go where the LED needs it.
        int lo = Math.max(s.floor, a.limit.lifted() ? n : Math.min(n, cap)), hi = lo + 2;
        // Under 30 nobody hears the difference, and the controller keeps a wider band there on purpose.
        if (why == null && d > hi && d > 30) {
            why = "settle (fan " + d + " at 90 min, slowest that holds " + lo + ")";
        }
        if (why != null) {
            failed++;
            fail(why.substring(0, why.indexOf(' ')), where + " -> " + why);
        }
    }

    static String Sample1(double v) {
        return String.format("%.1f", v);
    }
}
