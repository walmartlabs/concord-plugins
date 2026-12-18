package com.walmartlabs.concord.plugins.terraform;

/*-
 * *****
 * Concord
 * -----
 * Copyright (C) 2017 - 2026 Walmart Inc.
 * -----
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * =====
 */

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TerraformBinaryResolverTest {

    private static final Pattern VERSION_IN_URL = Pattern.compile("/terraform/([^/]+)/");

    @TempDir
    Path workDir;

    @TempDir
    Path archives;

    private final List<String> downloads = new CopyOnWriteArrayList<>();

    @Test
    public void differentToolVersionsGetSeparateBinaries() throws Exception {
        Path first = resolve(cfg("1.8.1"));
        Path second = resolve(cfg("1.9.0"));

        assertNotEquals(first, second);
        assertEquals("terraform 1.8.1", Files.readString(first));
        assertEquals("terraform 1.9.0", Files.readString(second));
        assertEquals(workDir.resolve(".terraform/versions/1.9.0/" + os() + "_amd64/terraform"), second);
    }

    @Test
    public void toolVersionTakesPrecedenceOverTheSharedBinary() throws Exception {
        Path shared = workDir.resolve(".terraform/terraform");
        Files.createDirectories(shared.getParent());
        Files.writeString(shared, "shared");

        Path binary = resolve(cfg("1.9.0"));

        assertEquals("terraform 1.9.0", Files.readString(binary));
        assertEquals("shared", Files.readString(shared));
    }

    @Test
    public void withoutToolVersionTheSharedBinaryIsUsed() throws Exception {
        Path shared = workDir.resolve(".terraform/terraform");
        Files.createDirectories(shared.getParent());
        Files.writeString(shared, "shared");

        Map<String, Object> cfg = new HashMap<>();
        cfg.put(TaskConstants.TOOL_ARCH_KEY, "amd64");

        assertEquals(shared, resolve(cfg));
        assertTrue(downloads.isEmpty());
    }

    @Test
    public void installedVersionIsNotDownloadedAgain() throws Exception {
        Path first = resolve(cfg("1.9.0"));
        Path second = resolve(cfg("1.9.0"));

        assertEquals(first, second);
        assertEquals(1, downloads.size());
    }

    @Test
    public void toolUrlIsUsedAsTheSourceOfTheVersion() throws Exception {
        Map<String, Object> cfg = cfg("1.9.0");
        cfg.put(TaskConstants.TOOL_URL_KEY, "https://mirror.example.com/terraform/1.9.0/custom.zip");

        Path binary = resolve(cfg);

        assertEquals(List.of("https://mirror.example.com/terraform/1.9.0/custom.zip"), downloads);
        assertEquals("terraform 1.9.0", Files.readString(binary));
    }

    @Test
    public void concurrentCallsForTheSameVersionShareOneBinary() throws Exception {
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Path>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Path> call = () -> {
                    start.await();
                    return resolve(cfg("1.9.0"));
                };
                results.add(executor.submit(call));
            }
            start.countDown();

            Path expected = workDir.resolve(".terraform/versions/1.9.0/" + os() + "_amd64/terraform");
            for (Future<Path> result : results) {
                assertEquals(expected, result.get());
            }
            assertEquals("terraform 1.9.0", Files.readString(expected));
        } finally {
            executor.shutdownNow();
        }

        try (Stream<Path> entries = Files.list(workDir.resolve(".terraform/versions/1.9.0"))) {
            assertEquals(List.of(os() + "_amd64"), entries.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    public void invalidToolVersionIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> resolve(cfg("../1.9.0")));
        assertTrue(downloads.isEmpty());
    }

    @Test
    public void invalidToolArchIsRejected() {
        Map<String, Object> cfg = cfg("1.9.0");
        cfg.put(TaskConstants.TOOL_ARCH_KEY, "../amd64");

        assertThrows(IllegalArgumentException.class, () -> resolve(cfg));
        assertTrue(downloads.isEmpty());
    }

    private Path resolve(Map<String, Object> cfg) throws Exception {
        TerraformBinaryResolver resolver = new TerraformBinaryResolver(cfg, workDir, true, this::download, null);
        return resolver.resolve().getExecutablePath();
    }

    private Path download(String url) throws IOException {
        downloads.add(url);

        Matcher m = VERSION_IN_URL.matcher(url);
        if (!m.find()) {
            throw new IOException("No version in " + url);
        }
        String version = m.group(1);

        Path archive = Files.createTempFile(archives, "terraform_" + version, ".zip");
        try (OutputStream out = Files.newOutputStream(archive); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("terraform"));
            zip.write(("terraform " + version).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return archive;
    }

    private static Map<String, Object> cfg(String toolVersion) {
        Map<String, Object> cfg = new HashMap<>();
        cfg.put(TaskConstants.TOOL_VERSION_KEY, toolVersion);
        cfg.put(TaskConstants.TOOL_ARCH_KEY, "amd64");
        return cfg;
    }

    private static String os() {
        String os = System.getProperty("os.name").toLowerCase();
        return os.contains("mac") ? "darwin" : "linux";
    }
}
