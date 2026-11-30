package es.rodrigonant.p2ai.xls2llm.portal.fileupload;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockMultipartFile;

import es.rodrigonant.p2ai.xls2llm.service.ProgressTracker;

@SpringBootTest
@AutoConfigureMockMvc
class UploadRecoveryEndpointTest {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProgressTracker progressTracker;

    @Test
    void returnsSavedPartialWorkbookAsAnAttachment() throws Exception {
        long uploadId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        Path output = Files.createTempFile("xls2llm-partial-", ".xlsx");
        byte[] content = "saved partial workbook".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(output, content);
        progressTracker.createJob(uploadId, 1, output.toString(), output.toString(), null, null);

        mockMvc.perform(get("/api/upload/{uploadId}/download", uploadId))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(content().bytes(content));
    }

    @Test
    void resumeEndpointRejectsUnknownUploadAndCompletedUpload() throws Exception {
        long unknownId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        mockMvc.perform(post("/api/upload/{uploadId}/resume", unknownId))
                .andExpect(status().isNotFound());

        long completedId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        Path input = Files.createTempFile("xls2llm-completed-", ".xlsx");
        progressTracker.createJob(completedId, 1, input.toString(), input.toString(), null, null);
        progressTracker.getProgress(completedId).complete();
        progressTracker.persist(completedId);

        mockMvc.perform(post("/api/upload/{uploadId}/resume", completedId))
                .andExpect(status().isNotFound())
                .andExpect(content().string(containsString("No resumable upload")));
    }

    @Test
    void resumeEndpointRejectsRunningJobAndReportsMissingSavedInput() throws Exception {
        long runningId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        Path runningInput = Files.createTempFile("xls2llm-running-", ".xlsx");
        progressTracker.createJob(runningId, 1, runningInput.toString(), runningInput.toString(), null, null);
        mockMvc.perform(post("/api/upload/{uploadId}/resume", runningId))
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("not interrupted")));

        long missingInputId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        progressTracker.createJob(missingInputId, 1,
                runningInput.resolveSibling("missing-input-" + missingInputId + ".xlsx").toString(),
                runningInput.toString(), null, null);
        progressTracker.getProgress(missingInputId).interrupt("simulated interruption");
        progressTracker.persist(missingInputId);

        mockMvc.perform(post("/api/upload/{uploadId}/resume", missingInputId))
                .andExpect(status().isGone())
                .andExpect(content().string(containsString("saved input file is missing")));
    }

    @Test
    void uploadEndpointRequiresAFile() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .multipart("/upload").file(new MockMultipartFile("file", "", "application/octet-stream", new byte[0])))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("An Excel file is required")));
    }
}
