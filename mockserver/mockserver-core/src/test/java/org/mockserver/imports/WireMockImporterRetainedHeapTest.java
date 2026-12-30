package org.mockserver.imports;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.test.RetainedHeap;

import java.io.File;
import java.nio.file.Files;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThan;

/**
 * Runs in the sequential surefire phase: {@link RetainedHeap} needs nothing else allocating in the JVM.
 */
public class WireMockImporterRetainedHeapTest {

    private static final int FILE_CHARACTERS = 256 * 1024;
    private static final int STUBS = 60;
    private static final long BUDGET = 1024 * 1024;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void manyStubsSharingOneLargeFileRetainLittleMoreThanTheBudget() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "large.txt").toPath(), "x".repeat(FILE_CHARACTERS - 16) + "{{request.path}}");
        String mappings = WireMockImporterInlineBudgetTest.stubsNaming("large.txt", STUBS);
        // loads the classes and static state the first import initialises, so they are not counted
        new WireMockImporter(BUDGET).importExpectations(mappings, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        long bounded = RetainedHeap.measurePerInstance(i ->
            new WireMockImporter(BUDGET).importExpectations(mappings, ImportRedaction.Options.enabled(), files.getAbsolutePath()), 4);
        long unbounded = RetainedHeap.measurePerInstance(i ->
            new WireMockImporter(Long.MAX_VALUE / 2).importExpectations(mappings, ImportRedaction.Options.enabled(), files.getAbsolutePath()), 2);

        // the unbounded import shows the measurement sees each stub's inlined copy
        assertThat("retained by an unbounded import", unbounded, greaterThan((long) STUBS * FILE_CHARACTERS / 2));
        assertThat("retained by a bounded import", bounded, lessThan(4 * BUDGET));
    }

    @Test
    public void inlineTemplatesWhoseReferencesGrowRetainLittleMoreThanTheBudget() {
        int segmentCharacters = 2_000;
        int references = 100;
        StringBuilder mappings = new StringBuilder("[");
        for (int i = 0; i < STUBS; i++) {
            mappings.append(i == 0 ? "" : ",")
                .append("{ \"request\": { \"urlPath\": \"/").append("s".repeat(segmentCharacters)).append(i).append("\" },")
                .append(" \"response\": { \"status\": 200, \"body\": \"").append("{{request.path.0}}".repeat(references))
                .append("\", \"transformers\": [ \"response-template\" ] } }");
        }
        String stubs = mappings.append("]").toString();
        // loads the classes and static state the first import initialises, so they are not counted
        new WireMockImporter(BUDGET).importExpectations(stubs);

        long bounded = RetainedHeap.measurePerInstance(i -> new WireMockImporter(BUDGET).importExpectations(stubs), 4);
        long unbounded = RetainedHeap.measurePerInstance(i -> new WireMockImporter(Long.MAX_VALUE / 2).importExpectations(stubs), 2);

        // the unbounded import shows the measurement sees each stub's translated template
        assertThat("retained by an unbounded import", unbounded, greaterThan((long) STUBS * segmentCharacters * references / 2));
        assertThat("retained by a bounded import", bounded, lessThan(4 * BUDGET));
    }
}
