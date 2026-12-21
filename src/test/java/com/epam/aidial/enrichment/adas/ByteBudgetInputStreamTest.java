package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.exception.PageTooLargeException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ByteBudgetInputStreamTest {

    @Test
    void bodyBelowTheBudgetIsReadWholeAndCounted() throws IOException {
        ByteBudgetInputStream in = new ByteBudgetInputStream(body(99), 100);

        assertThat(in.readAllBytes()).hasSize(99);
        assertThat(in.bytesRead()).isEqualTo(99);
    }

    @Test
    void bodyExactlyAtTheBudgetIsReadWhole() throws IOException {
        ByteBudgetInputStream in = new ByteBudgetInputStream(body(100), 100);

        assertThat(in.readAllBytes()).hasSize(100);
    }

    @Test
    void bodyPastTheBudgetStopsTheReadAtTheFirstReadThatPassesIt() throws IOException {
        ByteBudgetInputStream in = new ByteBudgetInputStream(body(1000), 100);
        byte[] buffer = new byte[64];

        assertThat(in.read(buffer)).isEqualTo(64);
        assertThatThrownBy(() -> in.read(buffer))
                .isInstanceOf(PageTooLargeException.class)
                .hasMessageContaining("100 bytes");
        // The reader was handed 64 bytes; the rest of the body was never passed on.
        assertThat(in.bytesRead()).isEqualTo(128);
    }

    @Test
    void singleByteReadsAndSkipsAreCountedToo() throws IOException {
        ByteBudgetInputStream in = new ByteBudgetInputStream(body(10), 5);

        assertThat(in.skip(5)).isEqualTo(5);
        assertThatThrownBy(in::read).isInstanceOf(PageTooLargeException.class);
    }

    @Test
    void anUnboundedStreamOnlyCounts() throws IOException {
        ByteBudgetInputStream in = new ByteBudgetInputStream(body(10_000), AdasJsonBody.UNBOUNDED);

        assertThat(in.readAllBytes()).hasSize(10_000);
        assertThat(in.bytesRead()).isEqualTo(10_000);
    }

    private static InputStream body(int size) {
        return new ByteArrayInputStream(new byte[size]);
    }
}
