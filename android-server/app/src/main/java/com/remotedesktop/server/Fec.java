package com.remotedesktop.server;

/**
 * Reed-Solomon erasure code over GF(2^8) used for packet-level FEC.
 * Mirror of linux-server/src/fec.h (must stay in sync). Primitive polynomial
 * x^8+x^4+x^3+x^2+1 (0x11D), generator alpha = 2.
 */
public final class Fec {
    private static final int PRIM_POLY = 0x11D;
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];
    private static final int[][] MUL = new int[256][256];
    private static final int[][][] GENERATOR = new int[17][5][];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= PRIM_POLY;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
        for (int a = 0; a < 256; a++) {
            for (int b = 0; b < 256; b++) {
                MUL[a][b] = (a == 0 || b == 0) ? 0 : EXP[LOG[a] + LOG[b]];
            }
        }
    }

    private Fec() {}

    private static int mul(int a, int b) {
        return MUL[a][b];
    }

    private static int inv(int a) {
        return a == 0 ? 0 : EXP[255 - LOG[a]];
    }

    private static int powAlpha(int e) {
        e %= 255;
        if (e < 0) e += 255;
        return EXP[e];
    }

    /** Systematic (K+P) x K generator matrix, packed row-major. */
    private static int[] buildGenerator(int k, int p) {
        int[] g = new int[(k + p) * k];
        int[] v = new int[(k + p) * k];
        for (int i = 0; i < k + p; i++) {
            int alphaI = powAlpha(i);
            int s = 1;
            for (int c = 0; c < k; c++) {
                v[i * k + c] = s;
                s = mul(s, alphaI);
            }
        }
        int[] aug = new int[k * 2 * k];
        for (int i = 0; i < k; i++) {
            System.arraycopy(v, i * k, aug, i * 2 * k, k);
            aug[i * 2 * k + k + i] = 1;
        }
        for (int i = 0; i < k; i++) {
            if (aug[i * 2 * k + i] == 0) {
                int t = i + 1;
                while (t < k && aug[t * 2 * k + i] == 0) t++;
                if (t == k) continue;
                for (int c = 0; c < 2 * k; c++) {
                    int tmp = aug[i * 2 * k + c];
                    aug[i * 2 * k + c] = aug[t * 2 * k + c];
                    aug[t * 2 * k + c] = tmp;
                }
            }
            int pivInv = inv(aug[i * 2 * k + i]);
            for (int c = 0; c < 2 * k; c++) {
                aug[i * 2 * k + c] = mul(aug[i * 2 * k + c], pivInv);
            }
            for (int j = 0; j < k; j++) {
                if (j == i) continue;
                int factor = aug[j * 2 * k + i];
                if (factor == 0) continue;
                for (int c = 0; c < 2 * k; c++) {
                    aug[j * 2 * k + c] ^= mul(factor, aug[i * 2 * k + c]);
                }
            }
        }
        for (int i = 0; i < k; i++) {
            for (int c = 0; c < k; c++) g[i * k + c] = (i == c) ? 1 : 0;
        }
        for (int j = 0; j < p; j++) {
            int rowBase = (k + j) * k;
            for (int i = 0; i < k; i++) {
                int acc = 0;
                for (int c = 0; c < k; c++) {
                    int mInv = aug[c * 2 * k + k + i];
                    int vv = v[(k + j) * k + c];
                    acc ^= mul(vv, mInv);
                }
                g[rowBase + i] = acc;
            }
        }
        return g;
    }

    private static int[] generator(int k, int p) {
        if (k < 1 || k > 16 || p < 1 || p > 4) return buildGenerator(k, p);
        int[] g = GENERATOR[k][p];
        if (g == null) {
            g = buildGenerator(k, p);
            GENERATOR[k][p] = g;
        }
        return g;
    }

    /**
     * Encode one FEC block. Data fragments are contiguous in src starting at
     * baseOffset, each occupying MAX_PAYLOAD_SIZE bytes except that the true
     * fragment length is fragLengths[c]. Returns P parity vectors of paddedLen
     * bytes.
     */
    public static byte[][] encodeBlock(int k, int p, byte[] src, int baseOffset,
                                       int[] fragLengths, int paddedLen) {
        byte[][] parity = new byte[p][paddedLen];
        if (k <= 0 || p <= 0 || paddedLen <= 0) return parity;
        int[] g = generator(k, p);
        for (int j = 0; j < p; j++) {
            byte[] out = parity[j];
            int rowBase = (k + j) * k;
            for (int c = 0; c < k; c++) {
                int coef = g[rowBase + c];
                if (coef == 0) continue;
                int dl = fragLengths[c];
                if (dl > paddedLen) dl = paddedLen;
                if (dl <= 0) continue;
                int off = baseOffset + c * Proto.MAX_PAYLOAD_SIZE;
                int[] mulRow = MUL[coef];
                for (int t = 0; t < dl; t++) {
                    out[t] ^= (byte) mulRow[src[off + t] & 0xFF];
                }
            }
        }
        return parity;
    }

    /**
     * Encode one FEC block from equal-length standalone frames (used by the
     * audio relay, whose 960-byte frames are not laid out with the video
     * MAX_PAYLOAD_SIZE stride).
     */
    public static byte[][] encodeFrames(int k, int p, byte[][] frames,
                                        int paddedLen) {
        byte[][] parity = new byte[p][paddedLen];
        if (k <= 0 || p <= 0 || paddedLen <= 0) return parity;
        int[] g = generator(k, p);
        for (int j = 0; j < p; j++) {
            byte[] out = parity[j];
            int rowBase = (k + j) * k;
            for (int c = 0; c < k && c < frames.length; c++) {
                int coef = g[rowBase + c];
                if (coef == 0) continue;
                byte[] src = frames[c];
                if (src == null) continue;
                int dl = Math.min(src.length, paddedLen);
                int[] mulRow = MUL[coef];
                for (int t = 0; t < dl; t++) {
                    out[t] ^= (byte) mulRow[src[t] & 0xFF];
                }
            }
        }
        return parity;
    }
}
