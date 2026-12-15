package io.github.local.esimh4probe;

import java.math.BigInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Version rules of the update check. No Android imports, so the JVM unit tests cover it. */
final class Versions {
    private static final Pattern VERSION = Pattern.compile("^[vV]?(\\d+(?:\\.\\d+)*)(?:\\+[A-Za-z0-9.-]+)?$");
    /** Release tags of the form "601-v0.6.1", with the version code in front. */
    private static final Pattern CODED_TAG = Pattern.compile("^(\\d+)-[vV]?(\\d+(?:\\.\\d+)*)$");
    /** At most 7 digits: older builds used the date (20261127) instead of a build number. */
    private static final Pattern NIGHTLY =
            Pattern.compile("^XiaomiEsimLPA-HyperOS4-v(.+)-nightly\\.(\\d{1,7})\\.zip$");

    /** A nightly module artifact; the build number in its name is the APK's version code. */
    static final class Nightly {
        final String version;
        final long code;

        private Nightly(String version, long code) {
            this.version = version;
            this.code = code;
        }

        String label() {
            return version + "(" + code + ")";
        }
    }

    private Versions() {}

    /** Null for anything else, such as debug, stable or APK artifacts. */
    static Nightly parseNightly(String artifactName) {
        Matcher match = NIGHTLY.matcher(artifactName);
        if (!match.matches()) return null;
        return new Nightly(match.group(1), Long.parseLong(match.group(2)));
    }

    /** "0.6.1(601)" for a coded tag, otherwise the tag itself. */
    static String label(String tag) {
        Matcher coded = CODED_TAG.matcher(tag);
        return coded.matches() ? coded.group(2) + "(" + coded.group(1) + ")" : tag;
    }

    /** Whether the release {@code tag} is newer than the installed build. */
    static boolean isNewer(String tag, String installedName, long installedCode) {
        Matcher coded = CODED_TAG.matcher(tag);
        if (coded.matches()) {
            return new BigInteger(coded.group(1)).compareTo(BigInteger.valueOf(installedCode)) > 0;
        }
        Matcher candidate = VERSION.matcher(tag);
        Matcher current = VERSION.matcher(installedName);
        if (!candidate.matches() || !current.matches()) {
            throw new IllegalArgumentException("Unrecognized release version: " + tag);
        }
        String[] next = candidate.group(1).split("\\.");
        String[] previous = current.group(1).split("\\.");
        for (int i = 0; i < Math.max(next.length, previous.length); i++) {
            BigInteger a = i < next.length ? new BigInteger(next[i]) : BigInteger.ZERO;
            BigInteger b = i < previous.length ? new BigInteger(previous[i]) : BigInteger.ZERO;
            int comparison = a.compareTo(b);
            if (comparison != 0) return comparison > 0;
        }
        return false;
    }
}
