import com.daleygames.fanlab.AutoHold;
import com.daleygames.fanlab.AutoHold193;
import com.daleygames.fanlab.OriginalAuto;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The scorecard: every controller through the same everyday situations on a simulated projector,
 * scored the way the owner hears it. Lower is better in every column.
 *
 * The yardstick is the original Auto (commit 06d6ffd), which always started quiet. A controller
 * that scores worse than it on a quiet column has made the projector louder somewhere.
 *
 * Plant: LED rise above the room for a fan duty, as measured in Presentation at Philips'
 * brightness, scaled per mode to the brightness in use (45/65/85/95), with the LED's own
 * near-instant jump (4 s), the fast pole (230 s) and the chassis (1500 s). Scaled so that
 * Normal 85 needs about 34 % and Presentation 95 about 42 % in a 24 C room, as on the projector.
 */
public final class Scorecard {

    // ---- the settings in use: Brightness boost on, the default brightness and targets ----
    static final int SUPER_ECO = 4, NIGHT = 1, NORMAL = 2, PRES = 3;
    static final int[] DRIVE = {0, 65, 85, 95, 45};
    static final double[] TARGET = {0, 55, 58, 60, 50};
    static final int FLOOR = 30;
    static final double ROOM = 24.0;
    /** Fan the owner starts to notice, and the most they want for any length of time. */
    static final int NOTICED = 35, LOUD = 40;

    // ---- the plant ----
    // Shares of the LED's rise above the room: its own surface (4 s), the fast pole, and the body.
    // Fitted to a real cold power-on in Presentation (16 Nov 2026, 20:08, 50 min, 0.45 C rms):
    // the body takes about 100 min, which is why the fan creeps up for the first hour.
    static final double DIE_SHARE = Double.parseDouble(System.getProperty("plant.die", "0.10"));
    static final double FAST_SHARE = Double.parseDouble(System.getProperty("plant.fastshare", "0.50"));
    static final double BODY_SHARE = 1.0 - DIE_SHARE - FAST_SHARE;
    static final double FAST_S = Double.parseDouble(System.getProperty("plant.fast", "300"));
    static final double BODY_S = Double.parseDouble(System.getProperty("plant.body", "6000"));
    static final int[] RISE_DUTY = {30, 35, 40, 45, 50, 55, 60, 70, 83};
    static final double[] RISE_PRES = {33.76, 29.92, 26.91, 24.9, 23.7, 22.3, 21.5, 20.2, 19.4};

    static double presRise(int duty) {
        if (duty < RISE_DUTY[0]) {
            double slope = (RISE_PRES[0] - RISE_PRES[1]) / (RISE_DUTY[1] - RISE_DUTY[0]);
            return RISE_PRES[0] + slope * 1.5 * (RISE_DUTY[0] - duty);
        }
        for (int i = 1; i < RISE_DUTY.length; i++) {
            if (duty <= RISE_DUTY[i]) {
                double f = (duty - RISE_DUTY[i - 1]) / (double) (RISE_DUTY[i] - RISE_DUTY[i - 1]);
                return RISE_PRES[i - 1] + f * (RISE_PRES[i] - RISE_PRES[i - 1]);
            }
        }
        return RISE_PRES[RISE_PRES.length - 1];
    }

    /** Heat scale per mode: proportional to drive up to Normal, steeper above it (measured). */
    static double heat(int lv) {
        return lv == PRES ? 1.38 : DRIVE[lv] * 0.01302;
    }

    static double rise(int duty, int lv) {
        return presRise(duty) * heat(lv);
    }

    /** The slowest fan that holds a mode at its target in a room, on this plant. */
    static int ideal(int lv, double room) {
        for (int d = FLOOR; d <= 83; d++) {
            if (room + rise(d, lv) <= TARGET[lv]) {
                return d;
            }
        }
        return 83;
    }

    // ---- the controllers ----
    interface Ctl {
        void resync(int duty);

        int step(double c, int lv, long ms);
    }

    interface Maker {
        Ctl make();
    }

    static final class Original implements Ctl {
        final OriginalAuto a = new OriginalAuto();

        public void resync(int d) {
            a.resync(d);
        }

        public int step(double c, int lv, long ms) {
            return a.step(c, TARGET[lv], FLOOR, ms);
        }
    }

    static final class Current implements Ctl {
        final AutoHold a = new AutoHold();

        Current() {
            a.setDrive(true);
        }

        public void resync(int d) {
            a.resync(d);
        }

        public int step(double c, int lv, long ms) {
            int d = a.step(c, TARGET[lv], FLOOR, lv, ms);
            a.takeEvent();
            a.takeLearnedDirty();
            return d;
        }
    }

    static final class V193 implements Ctl {
        final AutoHold193 a = new AutoHold193();

        V193() {
            a.setDrive(true);
            a.setDriveLevels(DRIVE);
        }

        public void resync(int d) {
            a.resync(d);
        }

        public int step(double c, int lv, long ms) {
            int d = a.step(c, TARGET[lv], FLOOR, lv, ms);
            a.takeEvent();
            a.takeLearnedDirty();
            return d;
        }
    }

    // ---- one simulated projector ----
    static final class Run {
        final Ctl ctl;
        final Random rng = new Random(7);
        double room = ROOM;
        double die, fast, slow;
        long ms = 1000L;
        int duty = 55;
        int lv = NORMAL;
        boolean scoring;

        // the score, over the scored stretch only
        int seconds, extra, overLoud, peak, reversals, lastDir, prev = -1;
        int overTarget, quietAt = -1, sinceScore;
        double peakOver = -99, fanSum;
        final java.util.ArrayList<Integer> hist = new java.util.ArrayList<>();

        /** Minutes until the fan stays within a point of where the stretch ends. */
        double settleMin() {
            if (hist.isEmpty()) {
                return 0;
            }
            int fin = hist.get(hist.size() - 1), last = -1;
            for (int i = 0; i < hist.size(); i++) {
                if (Math.abs(hist.get(i) - fin) > 1) {
                    last = i;
                }
            }
            return (last + 1) / 60.0;
        }

        /** Up and down you would notice: 3 or more points one way, then 3 or more back, within five minutes. */
        int swings() {
            java.util.ArrayList<int[]> legs = new java.util.ArrayList<>();   // {dir, size, endSecond}
            int dir = 0, size = 0;
            for (int i = 1; i < hist.size(); i++) {
                int dd = hist.get(i) - hist.get(i - 1);
                if (dd == 0) {
                    continue;
                }
                int nd = dd > 0 ? 1 : -1;
                if (nd != dir && dir != 0) {
                    legs.add(new int[] {dir, size, i - 1});
                    size = 0;
                }
                dir = nd;
                size += Math.abs(dd);
                if (i == hist.size() - 1) {
                    legs.add(new int[] {dir, size, i});
                }
            }
            if (dir != 0 && (legs.isEmpty() || legs.get(legs.size() - 1)[2] != hist.size() - 1)) {
                legs.add(new int[] {dir, size, hist.size() - 1});
            }
            int n = 0;
            for (int i = 1; i < legs.size(); i++) {
                int[] a = legs.get(i - 1), b = legs.get(i);
                if (a[1] >= 3 && b[1] >= 3 && b[2] - a[2] <= 300) {
                    n++;
                }
            }
            return n;
        }

        Run(Ctl ctl) {
            this.ctl = ctl;
            ctl.resync(duty);
        }

        void on(int level, int secs) {
            lv = level;
            for (int i = 0; i < secs; i++) {
                double c = room + die + fast + slow + rng.nextGaussian() * 0.05;
                duty = ctl.step(c, lv, ms);
                double tot = rise(duty, lv);
                die += (tot * DIE_SHARE - die) * (1.0 - Math.exp(-1.0 / 4.0));
                fast += (tot * FAST_SHARE - fast) * (1.0 - Math.exp(-1.0 / FAST_S));
                slow += (tot * BODY_SHARE - slow) * (1.0 - Math.exp(-1.0 / BODY_S));
                ms += 1000L;
                if (scoring) {
                    score(c);
                }
            }
        }

        /** Light engine off for a while; the projector hands the fan back at 55 % when it comes on. */
        void off(int secs) {
            die = 0.0;
            fast *= Math.exp(-secs / FAST_S);
            slow *= Math.exp(-secs / BODY_S);
            ms += secs * 1000L;
            duty = 55;
            ctl.resync(55);
        }

        void roomDrift(double to, int level, int secs) {
            double from = room;
            for (int i = 0; i < secs; i += 60) {
                room = from + (to - from) * i / (double) secs;
                on(level, Math.min(60, secs - i));
            }
            room = to;
        }

        void startScoring() {
            scoring = true;
            sinceScore = 0;
        }

        void score(double c) {
            hist.add(duty);
            seconds++;
            sinceScore++;
            fanSum += duty;
            // Fan beyond what holds the target (and never counting anything at or under 35).
            int need = Math.max(NOTICED, ideal(lv, room) + 1);
            if (duty > need) {
                extra += duty - need;
            }
            if (duty > LOUD) {
                overLoud++;
            }
            peak = Math.max(peak, duty);
            if (prev >= 0 && duty != prev) {
                int dir = duty > prev ? 1 : -1;
                // Only where it can be heard: a turn at or under 35 % is not noticed.
                if (lastDir != 0 && dir != lastDir && Math.max(duty, prev) > NOTICED) {
                    reversals++;
                }
                lastDir = dir;
            }
            prev = duty;
            double over = room + die + fast + slow - TARGET[lv];
            if (over > 0.5) {
                overTarget++;
            }
            peakOver = Math.max(peakOver, over);
            if (quietAt < 0 && duty <= Math.max(NOTICED, ideal(lv, room) + 1)) {
                quietAt = sinceScore;
            }
        }
    }

    // ---- the situations ----
    interface Situation {
        void play(Run r);
    }

    static final String[] NAMES = {
        "First ever power-on, Normal",
        "Power-on next evening, Normal",
        "Back from 15 min standby, Normal",
        "Normal -> Presentation",
        "Presentation -> Normal",
        "3 h film, room 22 -> 26 C",
        "Mode hopping every 10 min",
        "3 h film, room 26 -> 22 C",
        "First switch up of the evening",
        "First switch down of the evening",
        "3 h Presentation, room 26 -> 22 C",
    };

    static final Situation[] SITUATIONS = {
        r -> { r.startScoring(); r.on(NORMAL, 45 * 60); },
        r -> { r.on(NORMAL, 3 * 3600); r.on(PRES, 3600); r.on(NORMAL, 3600); r.off(12 * 3600); r.startScoring(); r.on(NORMAL, 45 * 60); },
        r -> { r.on(NORMAL, 2 * 3600); r.off(15 * 60); r.startScoring(); r.on(NORMAL, 45 * 60); },
        r -> { r.on(NORMAL, 2 * 3600); r.on(PRES, 3600); r.on(NORMAL, 2 * 3600); r.startScoring(); r.on(PRES, 45 * 60); },
        r -> { r.on(NORMAL, 2 * 3600); r.on(PRES, 2 * 3600); r.startScoring(); r.on(NORMAL, 45 * 60); },
        r -> { r.room = 22.0; r.on(NORMAL, 3600); r.startScoring(); r.roomDrift(26.0, NORMAL, 3 * 3600); },
        r -> { r.on(NORMAL, 2 * 3600); r.startScoring();
               int[] seq = {PRES, NIGHT, NORMAL, PRES, SUPER_ECO, NORMAL};
               for (int lv : seq) { r.on(lv, 10 * 60); } },
        r -> { r.room = 26.0; r.on(NORMAL, 3600); r.startScoring(); r.roomDrift(22.0, NORMAL, 3 * 3600); },
        // The evening before: Normal and Presentation both learned; then a night off.
        r -> { r.on(NORMAL, 2 * 3600); r.on(PRES, 3600); r.on(NORMAL, 3600); r.off(20 * 3600);
               r.on(NORMAL, 3600); r.startScoring(); r.on(PRES, 45 * 60); },
        r -> { r.on(NORMAL, 2 * 3600); r.on(PRES, 3600); r.on(NORMAL, 3600); r.off(20 * 3600);
               r.on(PRES, 3600); r.startScoring(); r.on(NORMAL, 45 * 60); },
        r -> { r.room = 26.0; r.on(PRES, 3600); r.startScoring(); r.roomDrift(22.0, PRES, 3 * 3600); r.on(PRES, 3600); },
    };

    static String pad(String s, int w) {
        StringBuilder b = new StringBuilder(s);
        while (b.length() < w) {
            b.append(' ');
        }
        return b.toString();
    }

    static String num(double v, int w) {
        String s = Math.abs(v - Math.rint(v)) < 1e-9 ? String.valueOf((long) Math.rint(v)) : String.format("%.1f", v);
        return pad("", Math.max(0, w - s.length())) + s;
    }

    /** {point-minutes of fan beyond need, min above 40, peak fan, min to quiet, reversals, min LED over target, worst over} */
    static double[] measure(Maker m, int k) {
        Run r = new Run(m.make());
        SITUATIONS[k].play(r);
        return new double[] {
            Math.round(r.extra / 6.0) / 10.0,
            Math.round(r.overLoud / 6.0) / 10.0,
            r.peak,
            r.quietAt < 0 ? 999 : Math.round(r.quietAt / 6.0) / 10.0,
            r.reversals,
            Math.round(r.overTarget / 6.0) / 10.0,
            Math.round(Math.max(0, r.peakOver) * 10) / 10.0,
            Math.round(r.settleMin() * 10) / 10.0,
            r.swings(),
        };
    }

    public static void main(String[] args) {
        String[] names = {"Original Auto", "Smart quiet 1.9.3", "Smart quiet (current)"};
        Maker[] makers = {Original::new, V193::new, Current::new};
        System.out.println("SCORECARD  (lower is better; Normal ideal " + ideal(NORMAL, ROOM)
                + " %, Presentation ideal " + ideal(PRES, ROOM) + " % in a " + (int) ROOM + " C room)");
        System.out.println();
        String head = pad("", 24) + " extra  >40%  peak  quiet  revs  hot  worst  settle swings";
        String units = pad("", 24) + "  pt.min  min  fan    min        min  over C    min";
        int worse = 0;
        double[][] totals = new double[makers.length][9];
        for (int k = 0; k < SITUATIONS.length; k++) {
            System.out.println(NAMES[k]);
            if (k == 0) {
                System.out.println(head);
                System.out.println(units);
            }
            double[] base = null;
            for (int i = 0; i < makers.length; i++) {
                double[] s = measure(makers[i], k);
                if (i == 0) {
                    base = s;
                }
                StringBuilder b = new StringBuilder("  " + pad(names[i], 22));
                int[] w = {6, 6, 6, 7, 6, 5, 7, 8, 7};
                for (int c = 0; c < s.length; c++) {
                    b.append(num(s[c], w[c]));
                    totals[i][c] += s[c];
                }
                if (i == makers.length - 1) {
                    // Louder than the original: more fan beyond need, a higher peak, slower to go
                    // quiet, or more back-and-forth. Small margins, so noise is not a failure.
                    String why = s[0] > base[0] + 1.0 ? "more fan than needed"
                            : s[2] > base[2] + 1 ? "higher peak"
                            : s[3] > base[3] + 0.5 ? "slower to go quiet"
                            // Back-and-forth that buys less fan (probing for a lower speed) is not louder.
                            : s[4] > base[4] + 2 && s[0] > base[0] - 1.0 ? "more back-and-forth" : null;
                    if (why != null) {
                        b.append("  <- LOUDER than the original: ").append(why);
                        worse++;
                    }
                }
                System.out.println(b);
            }
        }
        System.out.println();
        System.out.println("TOTAL");
        for (int i = 0; i < makers.length; i++) {
            StringBuilder b = new StringBuilder("  " + pad(names[i], 22));
            int[] w = {6, 6, 6, 7, 6, 5, 7, 8, 7};
            for (int c = 0; c < 9; c++) {
                b.append(num(Math.round(totals[i][c] * 10) / 10.0, w[c]));
            }
            System.out.println(b);
        }
        System.out.println();
        System.out.println(worse == 0 ? "PASS: no situation is louder than the original Auto."
                : "FAIL: " + worse + " situation(s) louder than the original Auto.");
        System.exit(worse == 0 ? 0 : 1);
    }
}
