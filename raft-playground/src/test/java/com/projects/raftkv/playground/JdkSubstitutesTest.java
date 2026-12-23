package com.projects.raftkv.playground;

import static org.assertj.core.api.Assertions.assertThat;

import com.projects.raftkv.playground.jdk.java.util.THexFormat;
import com.projects.raftkv.playground.jdk.java.util.TSplittableRandom;
import com.projects.raftkv.playground.jdk.java.util.zip.TCRC32C;
import java.util.HexFormat;
import java.util.SplittableRandom;
import java.util.zip.CRC32C;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** The browser build's stand-ins for JDK classes behave exactly like the real ones. */
class JdkSubstitutesTest {

    @Property
    void splittableRandomGivesTheJdksNumbers(@ForAll long seed, @ForAll @IntRange(min = 1) int bound) {
        SplittableRandom real = new SplittableRandom(seed);
        TSplittableRandom ours = new TSplittableRandom(seed);
        for (int i = 0; i < 20; i++) {
            assertThat(ours.nextInt()).isEqualTo(real.nextInt());
            assertThat(ours.nextInt(bound)).isEqualTo(real.nextInt(bound));
            assertThat(ours.nextInt(64)).isEqualTo(real.nextInt(64));
            assertThat(ours.nextLong()).isEqualTo(real.nextLong());
            assertThat(ours.nextDouble()).isEqualTo(real.nextDouble());
            assertThat(ours.nextBoolean()).isEqualTo(real.nextBoolean());
            real = real.split();
            ours = ours.split();
        }
    }

    @Property
    void crc32cMatchesTheJdk(@ForAll byte[] a, @ForAll byte[] b) {
        CRC32C real = new CRC32C();
        TCRC32C ours = new TCRC32C();
        real.update(a);
        ours.update(a);
        real.update(b, 0, b.length / 2);
        ours.update(b, 0, b.length / 2);
        assertThat(ours.getValue()).isEqualTo(real.getValue());
        real.reset();
        ours.reset();
        assertThat(ours.getValue()).isEqualTo(real.getValue());
    }

    @Property
    void hexMatchesTheJdk(@ForAll byte[] a) {
        assertThat(THexFormat.of().formatHex(a, 0, a.length)).isEqualTo(HexFormat.of().formatHex(a, 0, a.length));
    }
}
