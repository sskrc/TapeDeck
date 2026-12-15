package jp.tapedeck.audio;

/**
 * Compact cassette simulation, re-implemented from the signal chain of EffeTune's
 * "Cassette Artifacts" plugin (MIT, Frieve-A/effetune) and simplified for a 1 GHz
 * Cortex-A9: 1x-rate saturator, block-rate wow/flutter LFOs, no inaudible
 * ultrasonic losses.
 *
 * Chain per channel: trim -> Dolby encode -> 3180us flux boost -> 2x pre-emphasis ->
 * record band-limit -> saturation -> makeup -> bias erasure / bias shelf / coating
 * loss -> dropouts -> wow & flutter + azimuth delay -> head contour -> post-emphasis
 * -> 3180us HP -> hiss & modulation noise -> Dolby decode -> output.
 */
public final class TapeProcessor {
    // ---- tape formulations (TDK AD / SA / MA in the original)
    public static final int TYPE_I = 0, TYPE_II = 1, TYPE_IV = 2;
    static final double[] EQ_US = {120, 70, 70};
    static final double[] COATING_UM = {5.0, 5.0, 4.0};
    static final double[] HEADROOM_DB = {-11.0, -9.2, -7.8};
    static final double[] PREEMPH_DB = {11.6, 14.7, 8.9};
    static final double[] DCN_DB = {-48, -50, -52};
    static final double[] DS10 = {2.5, 3.0, 2.0};
    static final double[] HISS_FLOOR = {-56.5, -60.5, -58.0};

    // ---- deck grades: Portable / Consumer / Hi-Fi / Reference
    public static final int DECK_PORTABLE = 0, DECK_CONSUMER = 1, DECK_HIFI = 2, DECK_REFERENCE = 3;
    static final double[] TRIM_MAX_DB = {17.06, 21.73, 26.17, 29.85};
    static final double[] REC_BW = {12000, 18000, 24000, 30000};
    static final double[] LF_BOOST_DB = {5, 8, 10, 12};
    static final double[] AZ_WOBBLE = {4.0, 2.0, 1.0, 0.0};
    static final double[] CONTACT_MM = {0.70, 0.75, 0.87, 1.00};
    static final double[] HEAD_BUMP_DB = {3.0, 2.2, 1.5, 1.2};

    public static final int NR_OFF = 0, NR_B = 1, NR_C = 2;

    static final double V = 0.047625; // tape speed, m/s

    // ---- parameters (written from the UI thread, picked up at block start)
    public static final class Params {
        public int tape = TYPE_I, deck = DECK_CONSUMER, nr = NR_B;
        public float bias = 0f;        // -6..+6 dB
        public float recLevel = 9f;    // -12..+18 dB
        public float wowFlutter = 0.2f;// 0..1 %
        public float hiss = -60.5f;    // -92..-42 dB (<= -92 off)
        public float dropouts = 2f;    // events per minute
        public float azimuth = 2f;     // arcmin
        public boolean enabled = true;

        public Params copy() {
            Params p = new Params();
            p.tape = tape; p.deck = deck; p.nr = nr; p.bias = bias; p.recLevel = recLevel;
            p.wowFlutter = wowFlutter; p.hiss = hiss; p.dropouts = dropouts; p.azimuth = azimuth; p.enabled = enabled;
            return p;
        }
        boolean sameAs(Params o) {
            return o != null && tape == o.tape && deck == o.deck && nr == o.nr && bias == o.bias && recLevel == o.recLevel
                    && wowFlutter == o.wowFlutter && hiss == o.hiss && dropouts == o.dropouts && azimuth == o.azimuth
                    && enabled == o.enabled;
        }
    }

    private volatile Params pending = new Params();
    private Params cur;
    private float fs = 44100f;

    public void setParams(Params p) { pending = p.copy(); }

    /** Clears the delay line, so no audio from the previous position leaks out. */
    public void reset() {
        for (Ch c : ch) java.util.Arrays.fill(c.ring, 0f);
    }

    // ---------------------------------------------------------------- filters

    /** First-order section (1+s tz)/(1+s tp), matched at pole, DC and Nyquist. TDF. */
    static final class FO {
        float b0 = 1, b1, a1, z;
        void set(double tz, double tp, double fs) {
            double p = tp > 0 ? Math.exp(-1.0 / (tp * fs)) : 0;
            double nm = Math.sqrt((1 + sq(Math.PI * fs * tz)) / (1 + sq(Math.PI * fs * tp)));
            b0 = (float) (((1 - p) + (1 + p) * nm) / 2);
            b1 = (float) (((1 - p) - (1 + p) * nm) / 2);
            a1 = (float) -p;
        }
        void lowpass(double fc, double fs) { set(0, 1 / (2 * Math.PI * Math.min(fc, 0.45 * fs)), fs); }
        void highpass(double fc, double fs) {
            double t = 1 / (2 * Math.PI * fc);
            set(t, t, fs);
            b0 = (1 - a1) / 2; b1 = -b0;
        }
        void inverseOf(FO o) { b0 = 1 / o.b0; b1 = o.a1 / o.b0; a1 = o.b1 / o.b0; }
        void scale(float g) { b0 *= g; b1 *= g; }
        /** |H| at frequency f. */
        double mag(double f, double fs) {
            double w = 2 * Math.PI * f / fs;
            double c = Math.cos(w), s = Math.sin(w);
            double nr = b0 + b1 * c, ni = -b1 * s, dr = 1 + a1 * c, di = -a1 * s;
            return Math.sqrt((nr * nr + ni * ni) / (dr * dr + di * di));
        }
        float run(float x) { float y = b0 * x + z; z = b1 * x - a1 * y; return y; }
    }

    /** RBJ biquad, transposed direct form II. */
    static final class BQ {
        float b0 = 1, b1, b2, a1, a2, z1, z2;
        void lowpass(double f, double q, double fs) {
            f = Math.min(f, 0.45 * fs);
            double w = 2 * Math.PI * f / fs, c = Math.cos(w), al = Math.sin(w) / (2 * q), a0 = 1 + al;
            b0 = (float) ((1 - c) / 2 / a0); b1 = (float) ((1 - c) / a0); b2 = b0;
            a1 = (float) (-2 * c / a0); a2 = (float) ((1 - al) / a0);
        }
        void peak(double f, double q, double db, double fs) {
            double A = Math.pow(10, db / 40), w = 2 * Math.PI * f / fs, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            double a0 = 1 + al / A;
            b0 = (float) ((1 + al * A) / a0); b1 = (float) (-2 * c / a0); b2 = (float) ((1 - al * A) / a0);
            a1 = b1; a2 = (float) ((1 - al / A) / a0);
        }
        float run(float x) {
            float y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
    }

    static double sq(double x) { return x * x; }

    // ---------------------------------------------------------------- Dolby

    static final double INVREF_ENC = 1.0 / (Math.pow(10, -19.2 / 20) * 2 / Math.PI);

    /** One sliding-band stage (Dolby B = 1 stage, Dolby C = 2 stages with skew + anti-saturation). */
    static final class Dolby {
        float g, aSkew = 1, aCtl, att, rel, refMul = 1, invRef;
        boolean skew, antiSat;
        float[] table = new float[514];
        FO shelf = new FO();
        float kLP, lp, clp, d;

        void config(boolean c, int stage, double fs, double invRef) {
            double boost = c ? 11 : 10, fq = c ? 400 : 1700, atMs = c ? 8 : 20, rlMs = c ? 80 : 40;
            g = (float) (Math.pow(10, boost / 20) - 1);
            skew = c;
            aSkew = c ? (float) (1 - Math.exp(-2 * Math.PI * Math.min(12800, 0.45 * fs) / fs)) : 1f;
            antiSat = c;
            if (c) {
                double fz = stage == 0 ? 12000 : 15000, fp = stage == 0 ? 6000 : 5000;
                shelf.set(1 / (2 * Math.PI * fz), 1 / (2 * Math.PI * fp), fs);
            }
            refMul = (c && stage == 1) ? 10f : 1f;
            aCtl = (float) (1 - Math.exp(-2 * Math.PI * fq / fs));
            att = (float) (1 - Math.exp(-1 / (atMs * 1e-3 * fs)));
            rel = (float) (1 - Math.exp(-1 / (rlMs * 1e-3 * fs)));
            this.invRef = (float) invRef;
            double p = Math.log(100) / Math.log(101);
            for (int i = 0; i < table.length; i++) {
                double q = sq(i / 512.0) * 4;
                double corner = fq * Math.pow(1 + q / 0.01, p);
                double arg = 2 * Math.PI * corner / fs;
                table[i] = arg > 30 ? 1f : (float) (1 - Math.exp(-arg));
            }
        }
        void reset() { kLP = lp = clp = d = 0; shelf.z = 0; }

        private float coef() {
            float q = d * invRef * refMul;
            if (q > 4) q = 4;
            float idx = (float) Math.sqrt(q * 0.25f) * 512f;
            int i = (int) idx;
            if (i >= 512) return table[512];
            float f = idx - i;
            return table[i] + f * (table[i + 1] - table[i]);
        }

        float encode(float x) {
            float a = coef();
            float k = skew ? (kLP += aSkew * (x - kLP)) : x;
            lp += a * (k - lp);
            float hp = k - lp;
            float m = antiSat ? shelf.run(x) : x;
            clp += aCtl * (k - clp);
            float mag = Math.abs(k - clp);
            d += (mag > d ? att : rel) * (mag - d);
            return m + g * hp;
        }

        /** Exact per-sample inverse of encode(). */
        float decode(float y) {
            float a = coef();
            float direct = (antiSat ? shelf.b0 : 1f) + g * (1 - a) * aSkew;
            float state = (antiSat ? shelf.z : 0f) + g * (1 - a) * ((1 - aSkew) * (skew ? kLP : 0f) - lp);
            float z = (y - state) / direct;
            encode(z); // advance all states with the recovered input
            return z;
        }
    }

    // ---------------------------------------------------------------- per-channel state

    static final class Ch {
        Dolby[] enc = {new Dolby(), new Dolby()}, dec = {new Dolby(), new Dolby()};
        FO boost = new FO(), pre1 = new FO(), pre2 = new FO(), post1 = new FO(), post2 = new FO();
        FO erase = new FO(), biasShelf = new FO(), lossA = new FO(), hp3180 = new FO();
        FO hissHp = new FO(), hissLp = new FO();
        BQ recLp = new BQ(), bump1 = new BQ(), bump2 = new BQ();
        float env, modLp, dropGain = 1;
        float[] ring = new float[RING];
        float dropPh = -1, dropDepth, dropInc;
    }

    static final int RING = 2048, MASK = RING - 1;
    private final Ch[] ch = {new Ch(), new Ch()};

    // shared / derived
    private float trim = 1, makeup = 1, satB = 0.3f, envA, envR, hissGain, modGain, modK;
    private boolean hissOn, flutterOn;
    private int nr;
    private int base;
    private int writePos;
    private float azHalf;
    // transport
    private double capPh, hubPh, capInc, hubInc;
    private float fA, fB, kA, kB, capAmp, hubAmp, noiseAmp, devClamp;
    private float devPrev, devNext;
    private int lfoCount;
    static final int LFO_BLOCK = 16;
    // azimuth wobble
    private float azW1, azW2, azK, azScale, azTheta;
    // dropouts
    private double dropBudget, dropHazard;
    // rng
    private int sTransport = 0x9E3779B9 ^ 12345, sNoise = 0x85EBCA6B ^ 12345, sDrop = 0xC2B2AE35 ^ 12345, sAz = 0x27D4EB2F ^ 12345;

    public TapeProcessor() {
        configure(new Params(), 44100f);
    }

    public void setSampleRate(float sr) {
        if (sr != fs) configure(cur != null ? cur : pending, sr);
    }

    static int xs(int s) { s ^= s << 13; s ^= s >>> 17; s ^= s << 5; return s; }

    private float rnd(int which) {
        int s;
        switch (which) {
            case 0: s = sTransport = xs(sTransport); break;
            case 1: s = sNoise = xs(sNoise); break;
            case 2: s = sDrop = xs(sDrop); break;
            default: s = sAz = xs(sAz); break;
        }
        return (float) (((s & 0xffffffffL) * (1.0 / 2147483648.0)) - 1.0);
    }

    private float urand01(int which) { return (rnd(which) + 1f) * 0.5f; }

    private void configure(Params p, float sr) {
        boolean srChanged = sr != fs || cur == null;
        boolean nrChanged = cur == null || cur.nr != p.nr;
        fs = sr;
        cur = p.copy();
        int t = p.tape, g = p.deck;
        trim = (float) Math.pow(10, (-18 + p.recLevel) / 20);
        makeup = 1 / trim;
        double biasLin = Math.pow(10, p.bias / 20);
        satB = (float) ((Math.pow(10, -18 / 20.0) / 0.1157) * Math.pow(10, HEADROOM_DB[t] / 20) * Math.pow(biasLin, 0.7));
        envA = (float) (1 - Math.exp(-1 / (0.002 * fs)));
        envR = (float) (1 - Math.exp(-1 / (0.015 * fs)));
        nr = p.nr;

        double tau = EQ_US[t] * 1e-6;
        double pg = Math.pow(10, PREEMPH_DB[t] / 40);
        double G = Math.pow(10, LF_BOOST_DB[g] / 20);
        double T = Math.pow(10, TRIM_MAX_DB[g] / 20);
        double fT = 0.742 * V / (2 * Math.PI * COATING_UM[t] * 1e-6);
        double eraseFc = 40000 / Math.pow(biasLin, 1.1);
        double shelfDb = biasShelfDb(t, p.bias, sr);
        double sg = Math.pow(10, shelfDb / 20), w8 = 2 * Math.PI * 8000;

        for (Ch c : ch) {
            c.boost.set(3180e-6, 3180e-6 * G, fs);
            c.boost.scale((float) G);
            c.pre1.set(tau, tau / pg, fs);
            float n = (float) c.pre1.mag(1000, fs);
            c.pre1.scale(1 / n);
            c.pre2.b0 = c.pre1.b0; c.pre2.b1 = c.pre1.b1; c.pre2.a1 = c.pre1.a1;
            c.post1.inverseOf(c.pre1);
            c.post2.inverseOf(c.pre2);
            c.recLp.lowpass(REC_BW[g], 0.7071, fs);
            c.erase.lowpass(eraseFc, fs);
            c.biasShelf.set(Math.sqrt(sg) / w8, 1 / (Math.sqrt(sg) * w8), fs);
            c.lossA.lowpass(fT * T, fs);
            double fb = 1 * V / (CONTACT_MM[g] * 1e-3);
            c.bump1.peak(fb, 1, HEAD_BUMP_DB[g], fs);
            c.bump2.peak(2 * fb, 2, -HEAD_BUMP_DB[g] / 2, fs);
            c.hp3180.highpass(50.05, fs);
            c.hissHp.highpass(60, fs);
            c.hissLp.lowpass(12000, fs);
            double invDec = INVREF_ENC * trim;
            for (int s = 0; s < 2; s++) {
                c.enc[s].config(p.nr == NR_C, s, fs, INVREF_ENC);
                c.dec[s].config(p.nr == NR_C, s, fs, invDec);
            }
            if (nrChanged || srChanged) { c.enc[0].reset(); c.enc[1].reset(); c.dec[0].reset(); c.dec[1].reset(); }
        }

        // hiss + modulation noise
        hissOn = p.hiss > -92 && p.enabled;
        double hissRms = Math.pow(10, (HISS_FLOOR[t] + (p.hiss + 60.5) - 18) / 20) * 0.7071;
        hissGain = (float) (hissRms / (0.57735 * aWeightedRms(ch[0].hissHp, ch[0].hissLp)));
        double fm = V / (2 * Math.PI * 30e-6);
        modK = (float) (1 - Math.exp(-2 * Math.PI * fm / fs));
        double lpRms = Math.sqrt(modK / (2 - modK));
        modGain = (float) (Math.pow(10, (DCN_DB[t] + p.hiss + 60.5) / 20) / (0.57735 * lpRms));

        // transport
        base = Math.round(0.0035f * fs);
        flutterOn = p.wowFlutter > 0;
        capInc = 2 * Math.PI * 6.8907 / fs;
        hubInc = 2 * Math.PI * 0.42110 / fs;
        if (srChanged) { capPh = urand01(0) * 2 * Math.PI; hubPh = urand01(0) * 2 * Math.PI; }
        kA = (float) (1 - Math.exp(-2 * Math.PI * 40 / fs));
        kB = (float) (1 - Math.exp(-2 * Math.PI * 1 / fs));
        double sigD = sigmaDelta(kA, kB);
        capAmp = (float) (p.wowFlutter * 0.00905396 * fs / (2 * Math.PI * 6.8907));
        hubAmp = (float) (p.wowFlutter * 0.00543237 * fs / (2 * Math.PI * 0.42110));
        noiseAmp = (float) (p.wowFlutter * 0.00633777 / sigD);

        // azimuth
        azK = (float) (1 - Math.exp(-2 * Math.PI * 0.5 / fs));
        double pp = 1 - azK;
        double var = Math.pow(azK, 4) * (1 + pp * pp) / Math.pow(1 - pp * pp, 3);
        azScale = (float) (AZ_WOBBLE[g] / (0.57735 * Math.sqrt(var)));
        azTheta = p.azimuth;
        float azMaxHalf = (float) (0.5 * 0.9e-3 / V * fs * (6 + 4 * AZ_WOBBLE[g]) * Math.PI / 10800);
        devClamp = base - 4 - azMaxHalf - 2;

        // dropouts: hazard per sample = dp*(1+N)/2/(60 fs), N = 2
        dropHazard = p.dropouts * 1.5 / (60.0 * fs);
        if (srChanged) dropBudget = -Math.log(1 - urand01(2) * 0.999);
    }

    /** RMS of fB[n]-fB[n-1] for unit-variance-ish uniform drive (numeric, as in the original). */
    static double sigmaDelta(double kA, double kB) {
        double sum = 0;
        for (int k = 0; k < 1024; k++) {
            double w = Math.PI * (k + 0.5) / 1024, c = Math.cos(w);
            double ha = kA * kA / (1 - 2 * (1 - kA) * c + sq(1 - kA));
            double hb = kB * kB / (1 - 2 * (1 - kB) * c + sq(1 - kB));
            sum += (2 - 2 * c) * ha * hb;
        }
        return Math.sqrt(sum / 1024 / 3);
    }

    /** A-weighted RMS gain of hp*lp for white noise, normalised to 1 kHz. */
    double aWeightedRms(FO hp, FO lp) {
        double a1k = aWeight(1000), sum = 0;
        int n = 4096;
        for (int k = 0; k < n; k++) {
            double f = (k + 0.5) / n * fs / 2;
            double h = hp.mag(f, fs) * lp.mag(f, fs) * aWeight(f) / a1k;
            sum += h * h;
        }
        return Math.sqrt(sum / n);
    }

    static double aWeight(double f) {
        double f2 = f * f;
        return 12194.0 * 12194.0 * f2 * f2 /
                ((f2 + 20.6 * 20.6) * Math.sqrt((f2 + 107.7 * 107.7) * (f2 + 737.9 * 737.9)) * (f2 + 12194.0 * 12194.0));
    }

    /** Bias sensitivity shelf in dB for a given bias offset (0 dB at bs = 0). */
    double biasShelfDb(int t, double bs, double sr) {
        double peakBs = -Math.sqrt(DS10[t] / 0.2);
        double target = Math.pow(10, DS10[t] / 20) * eraseMag(0, sr) / eraseMag(peakBs, sr);
        double lo = 1, hi = 1e6;
        double w8 = 2 * Math.PI * 8000;
        FO f = new FO();
        for (int i = 0; i < 30; i++) {
            double mid = Math.sqrt(lo * hi);
            f.set(Math.sqrt(mid) / w8, 1 / (Math.sqrt(mid) * w8), sr);
            if (f.mag(10000, sr) < target) lo = mid; else hi = mid;
        }
        double gPeak = Math.sqrt(lo * hi);
        double r0 = Math.sqrt(peakBs * peakBs + 0.25);
        double slope = 20 * Math.log10(gPeak) / (r0 - 0.5);
        double db = slope * (r0 - Math.sqrt(sq(bs - peakBs) + 0.25));
        return Math.max(-40, Math.min(40, db));
    }

    private double eraseMag(double bs, double sr) {
        FO f = new FO();
        f.lowpass(40000 / Math.pow(Math.pow(10, bs / 20), 1.1), sr);
        return f.mag(10000, sr);
    }

    // ---------------------------------------------------------------- processing

    /** Meters (post-processing peak per block), read by the UI. */
    public volatile float peakL, peakR;

    /** In-place stereo processing of n frames. */
    public void process(float[] l, float[] r, int n) {
        Params p = pending;
        if (!p.sameAs(cur)) configure(p, fs);
        if (!cur.enabled) {
            meter(l, r, n);
            return;
        }
        Ch cl = ch[0], cr = ch[1];
        final float tr = trim, mk = makeup, B = satB, eA = envA, eR = envR;
        final boolean dolby = nr != NR_OFF, dolbyC = nr == NR_C;
        for (int i = 0; i < n; i++) {
            // ---- transport trajectory (block-rate LFO, linear interpolation)
            if (lfoCount == 0) {
                devPrev = devNext;
                float u = rnd(0);
                // advance the two-pole noise by a block
                for (int k = 0; k < LFO_BLOCK; k++) { fA += kA * (u - fA); fB += kB * (fA - fB); }
                capPh += capInc * LFO_BLOCK; hubPh += hubInc * LFO_BLOCK;
                if (capPh > 2 * Math.PI) capPh -= 2 * Math.PI;
                if (hubPh > 2 * Math.PI) hubPh -= 2 * Math.PI;
                float dev = flutterOn ? (float) (Math.sin(capPh) * capAmp + Math.sin(hubPh) * hubAmp) + fB * noiseAmp : 0f;
                if (dev > devClamp) dev = devClamp; else if (dev < -devClamp) dev = -devClamp;
                devNext = dev;
                // azimuth wobble (two one-poles at 0.5 Hz)
                float ua = rnd(3);
                for (int k = 0; k < LFO_BLOCK; k++) { azW1 += azK * (ua - azW1); azW2 += azK * (azW1 - azW2); }
                double wob = azScale * azW2;
                double lim = 4 * AZ_WOBBLE[cur.deck];
                if (wob > lim) wob = lim; else if (wob < -lim) wob = -lim;
                double theta = (azTheta + wob) * Math.PI / 10800;
                azHalf = (float) (0.5 * 0.9e-3 / V * fs * theta);
            }
            float dev = devPrev + (devNext - devPrev) * (lfoCount / (float) LFO_BLOCK);
            if (++lfoCount == LFO_BLOCK) lfoCount = 0;

            // ---- dropouts (shared budget, event picks a channel or the whole tape)
            if (dropHazard > 0) {
                dropBudget -= dropHazard;
                if (dropBudget <= 0) {
                    float L = (float) (1e-4 * Math.exp(urand01(2) * Math.log(10)));
                    float u = urand01(2);
                    float depth = (float) (1 - Math.pow(10, -(3 + 27 * u * u) / 20));
                    float scope = urand01(2) * 3;
                    float inc = (float) (V / (L * fs));
                    if (scope < 1) { startDrop(cl, depth, inc); startDrop(cr, depth, inc); }
                    else startDrop(scope < 2 ? cl : cr, depth, inc);
                    dropBudget += -Math.log(1 - urand01(2) * 0.999);
                }
            }

            l[i] = chan(cl, l[i], tr, mk, B, eA, eR, dolby, dolbyC, dev + azHalf);
            r[i] = chan(cr, r[i], tr, mk, B, eA, eR, dolby, dolbyC, dev - azHalf);
            writePos = (writePos + 1) & MASK;
        }
        // denormal flush
        for (Ch c : ch) {
            if (Math.abs(c.env) < 1e-20f) c.env = 0;
            if (Math.abs(c.modLp) < 1e-20f) c.modLp = 0;
        }
        meter(l, r, n);
    }

    private void meter(float[] l, float[] r, int n) {
        float pl = 0, pr = 0;
        for (int i = 0; i < n; i++) {
            float a = Math.abs(l[i]), b = Math.abs(r[i]);
            if (a > pl) pl = a;
            if (b > pr) pr = b;
        }
        peakL = pl; peakR = pr;
    }

    private static void startDrop(Ch c, float depth, float inc) {
        if (c.dropPh >= 0) return; // slot busy
        c.dropPh = 0; c.dropDepth = depth; c.dropInc = inc;
    }

    private float chan(Ch c, float x, float tr, float mk, float B, float eA, float eR,
                       boolean dolby, boolean dolbyC, float delay) {
        if (x != x) x = 0; // NaN guard
        // record
        x *= tr;
        if (dolby) { x = c.enc[0].encode(x); if (dolbyC) x = c.enc[1].encode(x); }
        x = c.boost.run(x);
        x = c.pre1.run(x);
        x = c.pre2.run(x);
        x = c.recLp.run(x);
        // saturation: algebraic sigmoid with level-dependent ceiling, asymmetric
        float ax = x < 0 ? -x : x;
        c.env += (ax > c.env ? eA : eR) * (ax - c.env);
        float e = c.env * 0.25f / B;
        float cc = B / (1 + (e > 1 ? 1 : e));
        if (x < 0) cc *= 1.12f;
        float t = x / cc;
        x = x / (float) Math.sqrt(1 + t * t);
        x *= mk;
        // playback losses
        x = c.erase.run(x);
        x = c.biasShelf.run(x);
        x = c.lossA.run(x);
        // dropout envelope
        if (c.dropPh >= 0) {
            float ph = c.dropPh;
            x *= 1 - c.dropDepth * (0.5f - 0.5f * (float) Math.cos(2 * Math.PI * ph));
            ph += c.dropInc;
            c.dropPh = ph >= 1 ? -1 : ph;
        }
        // transport: write, then cubic-Hermite read at base + deviation
        float[] ring = c.ring;
        ring[writePos] = x;
        float rp = writePos - base - delay + RING;
        int i1 = (int) rp;
        float f = rp - i1;
        float y0 = ring[(i1 - 1) & MASK], y1 = ring[i1 & MASK], y2 = ring[(i1 + 1) & MASK], y3 = ring[(i1 + 2) & MASK];
        float c1 = 0.5f * (y2 - y0);
        float c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3;
        float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
        x = ((c3 * f + c2) * f + c1) * f + y1;
        // reproduce head
        x = c.bump1.run(x);
        x = c.bump2.run(x);
        x = c.post1.run(x);
        x = c.post2.run(x);
        x = c.hp3180.run(x);
        // hiss + modulation noise
        if (hissOn) {
            float h = c.hissLp.run(c.hissHp.run(rnd(1))) * hissGain * mk;
            c.modLp += modK * (rnd(1) - c.modLp);
            float m = c.modLp * modGain;
            if (m > 0.5f) m = 0.5f; else if (m < -0.5f) m = -0.5f;
            x = (x + h) * (1 + m);
        }
        // playback NR
        if (dolby) { if (dolbyC) x = c.dec[1].decode(x); x = c.dec[0].decode(x); }
        if (x > 4f) x = 4f; else if (x < -4f) x = -4f;
        return x;
    }
}
