package instructive.analyse.report;

import instructive.recording.MemoryProfile.Sample;
import static instructive.recording.MemoryProfile.*;

/** Decode recorded source fields on the analysis host, never using that host's CPU. */
final class MemorySource {
    private MemorySource() {}

    static String operation(Sample s) {
        if (s.has(LOAD)) return s.has(STORE) ? "rmw" : "load";
        return s.has(STORE) ? "store" : "other";
    }

    static String level(Sample s) {
        long src = s.source();
        if (s.has(SPE)) {
            // SPE source numbers are implementation-defined. Report architectural events.
            if ((src & 512) != 0) return "LLC-miss";
            if ((src & 256) != 0) return "LLC-access";
            if ((src & (1 << 20)) != 0) return "L2-miss";
            if ((src & (1 << 19)) != 0) return "L2-access";
            if ((src & 8) != 0) return "L1-refill";
            if ((src & 4) != 0) return "L1-access";
            return "?";
        }
        int legacy = (int) (src >>> 5) & 0x3fff;
        String level = switch ((int) (src >>> 33) & 15) {
            case 1 -> "L1";
            case 2 -> "L2";
            case 3 -> "L3";
            case 4 -> "L4";
            case 5 -> "L2-MHB";
            case 6 -> "MSC";
            case 7 -> "L0";
            case 8 -> "uncached";
            case 9 -> "CXL";
            case 10 -> "IO";
            case 11 -> "cache";
            case 12 -> "LFB";
            case 13 -> "RAM";
            case 14 -> "PMEM";
            default -> switch (legacy & ~7) {
                case 8 -> "L1";
                case 16 -> "LFB";
                case 32 -> "L2";
                case 64 -> "L3";
                case 128, 256, 512 -> "RAM";
                case 1024, 2048 -> "cache";
                case 4096 -> "IO";
                case 8192 -> "uncached";
                default -> "?";
            };
        };
        return (remote(s) ? "remote-" : "") + level + ((legacy & 4) != 0 ? "-miss" : "");
    }

    static boolean remote(Sample s) {
        return s.has(SPE) ? (s.source() & 1024) != 0 :
                (s.source() & ((1L << 37) | (0xf00L << 5))) != 0;
    }

    static String tlb(Sample s) {
        if (s.has(SPE)) return (s.source() & 32) != 0 ? "walk" : (s.source() & 16) != 0 ? "access" : "?";
        int tlb = (int) (s.source() >>> 26) & 127;
        String level = (tlb & 64) != 0 ? "OS" : (tlb & 32) != 0 ? "walker" :
                (tlb & 16) != 0 ? "L2" : (tlb & 8) != 0 ? "L1" : "";
        String hit = (tlb & 4) != 0 ? "miss" : (tlb & 2) != 0 ? "hit" : "";
        if (level.isEmpty()) return hit.isEmpty() ? "?" : hit;
        return hit.isEmpty() ? level : level + "-" + hit;
    }

    static String snoop(Sample s) {
        if (s.has(SPE)) return (s.source() & (1 << 23)) != 0 ? "snooped" : "?";
        if ((s.source() & (1L << 23)) != 0) return "HITM";
        if ((s.source() & (1L << 38)) != 0) return "FWD";
        if ((s.source() & (1L << 39)) != 0) return "peer";
        return switch ((int) (s.source() >>> 19) & 31) {
            case 2 -> "none";
            case 4 -> "hit";
            case 8 -> "miss";
            default -> "?";
        };
    }

    static String blocked(Sample s) {
        if (s.has(SPE)) return "?";
        return switch ((int) (s.source() >>> 40) & 7) {
            case 2 -> "data";
            case 4 -> "address";
            case 6 -> "data+address";
            default -> "?";
        };
    }
}
