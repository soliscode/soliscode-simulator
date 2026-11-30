/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.connector.fixp.sbe.oe.generated.ExecutionReportDecoder;
import com.soliscode.simulator.connector.fixp.sbe.session.generated.NegotiateDecoder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 R-33, AC-78: the two SBE schemas the FIXP codecs are generated
 * from are byte for byte the copies recorded, and the session schema has
 * its notice beside it, with its licence.
 */
final class FixpSchemasTest {

    private static final Path SCHEMAS = Path.of("src/main/sbe");

    @Test
    void theSessionSchemaIsThePublishedOneByteForByte() throws Exception {
        assertThat(sha256(SCHEMAS.resolve("fixp-session.xml")))
                .isEqualTo("e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1");
        assertThat(NegotiateDecoder.SCHEMA_ID).isEqualTo(FixpFraming.SESSION_SCHEMA_ID);
        assertThat(NegotiateDecoder.SCHEMA_VERSION).isZero();
    }

    @Test
    void theApplicationSchemaIsTheMarketsReleaseByteForByte() throws Exception {
        assertThat(sha256(SCHEMAS.resolve("oe-sbe-v1.xml")))
                .isEqualTo("f8ce7f9bce185c0f33d96e869304f6c26a12e07a87504fa17187ecb9684a339e");
        assertThat(ExecutionReportDecoder.SCHEMA_ID).isEqualTo(OeSbeV1Application.SCHEMA_ID);
        assertThat(ExecutionReportDecoder.SCHEMA_VERSION).isEqualTo(OeSbeV1Application.VERSION);
    }

    @Test
    void theSessionSchemaHasItsNoticeAndLicence() throws IOException {
        final String notice = Files.readString(SCHEMAS.resolve("fixp-session.NOTICE.md"));
        assertThat(notice).contains("FIX Protocol Ltd.").contains("Attribution-NoDerivatives 4.0")
                .contains("e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1")
                .contains("d0b241b438ab61189da92db3056ca56146f1c25e");
        assertThat(Files.readString(Path.of("../NOTICE"))).contains("FIXP 1.1 SBE session schema")
                .contains("CC BY-ND 4.0");
    }

    private static String sha256(final Path file) throws IOException, NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
