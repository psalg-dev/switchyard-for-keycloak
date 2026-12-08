// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.proxy.common.ConfigTest;

class SpillStartTest {

    private static final long MIB = 1024 * 1024;

    @TempDir
    Path dir;

    private static List<String> logOf(Runnable action) {
        var lines = new ArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(SpillDirectory.class.getName());
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getLevel() + " " + new SimpleFormatter().formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
        }
        return lines;
    }

    private static byte[] records(int count, boolean truncateLast) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        for (int i = 0; i < count; i++) {
            byte[] rest = new byte[12 + 5 + 16];
            out.writeLong(i + 1);
            out.writeLong(rest.length);
            out.write(rest);
        }
        byte[] all = bytes.toByteArray();
        return truncateLast ? java.util.Arrays.copyOf(all, all.length - 10) : all;
    }

    // R-CFG-16
    @Test
    void refusesAMemorySizeBelow1K() {
        var e = assertThrows(IllegalStateException.class, () -> new SpillDirectory("", 2048 * MIB, 1023));
        assertTrue(e.getMessage().contains("switchyard.queue.memory-size") && e.getMessage().contains("1K"), e.getMessage());
        new SpillDirectory("", 2048 * MIB, 1024);
    }

    // R-PRX-75
    @Test
    void anEmptyDirectoryTurnsTheSpillOff() {
        var lines = logOf(() -> assertFalse(new SpillDirectory("", 2048 * MIB, 64 * MIB).enabled()));
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("INFO ") && lines.get(0).contains("off") && lines.get(0).contains("memory-size"), lines.get(0));
    }

    // R-PRX-72, R-PRX-73, R-PRX-75
    @Test
    void createsTheDirectoryOwnerOnlyAndLogsTheLimits() throws IOException {
        Path spill = dir.resolve("nested/spill");
        var lines = logOf(() -> {
            var start = new SpillDirectory(spill.toString(), 1024, 64 * MIB);
            assertTrue(start.enabled());
            assertEquals(spill.toAbsolutePath(), start.directory());
        });
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(spill)));
        }
        try (var files = Files.list(spill)) {
            assertEquals(List.of(), files.toList());
        }
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("INFO ") && l.contains(spill.toString())), lines.toString());
    }

    // R-PRX-73
    @Test
    void refusesToStartOnADirectoryItCannotCreate() throws IOException {
        Path file = Files.writeString(dir.resolve("a-file"), "x");
        Path spill = file.resolve("spill");
        var e = assertThrows(IllegalStateException.class, () -> new SpillDirectory(spill.toString(), 1024, 64 * MIB));
        assertTrue(e.getMessage().contains(spill.toString()) && e.getCause() != null && e.getMessage().contains(e.getCause().getClass().getSimpleName()), e.getMessage());
    }

    // R-PRX-81
    @Test
    void deletesTheFilesOfAPreviousRunAndCountsTheParkedKeys() throws IOException {
        Files.write(dir.resolve("keys-BLUE.dat"), records(3, false));
        Files.write(dir.resolve("keys-GREEN.dat"), records(2, true));
        Files.write(dir.resolve("spill-GREEN-0.seg"), new byte[100]);
        Files.write(dir.resolve("spill-GREEN-7.seg"), new byte[100]);
        Files.writeString(dir.resolve("other.txt"), "keep");

        var lines = logOf(() -> new SpillDirectory(dir.toString(), 1024, 64 * MIB));

        try (var files = Files.list(dir)) {
            assertEquals(List.of("other.txt"), files.map(f -> f.getFileName().toString()).toList());
        }
        var warns = lines.stream().filter(l -> l.startsWith("WARN ")).toList();
        assertEquals(1, warns.size(), lines.toString());
        assertTrue(warns.get(0).contains("4 parked keys"), warns.get(0));
    }

    @Test
    void anEmptyDirectoryLogsNoWarning() {
        var lines = logOf(() -> new SpillDirectory(dir.toString(), 1024, 64 * MIB));
        assertTrue(lines.stream().noneMatch(l -> l.startsWith("WARN ")), lines.toString());
    }

    // R-PRX-74
    @Test
    void warnsWhenTheFreeSpaceIsBelowTheMaximum() {
        var lines = logOf(() -> new SpillDirectory(dir.toString(), Long.MAX_VALUE / 2, 64 * MIB));
        var warns = lines.stream().filter(l -> l.startsWith("WARN ")).toList();
        assertEquals(1, warns.size(), lines.toString());
        assertTrue(warns.get(0).contains("free space") && warns.get(0).contains(String.valueOf(Long.MAX_VALUE / 2)), warns.get(0));
    }

    // R-PRE-16
    @Test
    void theSpaceCountsTheSpillFilesAndNotOtherFiles() throws IOException {
        var start = new SpillDirectory(dir.toString(), 1024, 64 * MIB);
        Files.write(dir.resolve("spill-GREEN-1.seg"), new byte[300]);
        Files.write(dir.resolve("keys-GREEN.dat"), new byte[20]);
        Files.write(dir.resolve("other.txt"), new byte[5000]);

        var space = start.space();
        assertEquals(320, space.files());
        assertEquals(1024, space.maxSize());
        assertTrue(space.usable() > 0);
        assertNull(space.error());
        assertNull(new SpillDirectory("", 1024, 64 * MIB).space());
    }

    @Test
    void optionalValueFromConfigIsPassedThrough() {
        var config = ConfigTest.map(java.util.Map.of("switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret",
                "switchyard.clusters.blue.url", "http://blue:8080", "switchyard.clusters.green.url", "http://green:8080",
                "switchyard.queue.spill-directory", ""));
        assertEquals(Optional.empty(), config.queue().spillDirectory());
    }
}
