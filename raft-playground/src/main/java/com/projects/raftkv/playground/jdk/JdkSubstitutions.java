package com.projects.raftkv.playground.jdk;

import java.util.Set;
import org.teavm.extension.spi.substitution.SimpleSubstitutionPolicy;
import org.teavm.extension.spi.substitution.SubstitutionSink;

/**
 * Tells TeaVM where to find the few JDK classes the project uses that TeaVM's own class library lacks:
 * {@code java.util.X} is compiled from {@code com.projects.raftkv.playground.jdk.java.util.TX}. Only the
 * browser build sees these; on the JVM the real JDK classes are used.
 */
public final class JdkSubstitutions extends SimpleSubstitutionPolicy {
    private static final Set<String> CLASSES = Set.of(
            "java.util.SplittableRandom", "java.util.zip.CRC32C", "java.util.HexFormat");

    @Override
    public void contribute(SubstitutionSink sink) {
        sink.selectClasses(CLASSES::contains)
                .packagePrefix("com.projects.raftkv.playground.jdk.")
                .simpleNamePrefix("T");
    }
}
