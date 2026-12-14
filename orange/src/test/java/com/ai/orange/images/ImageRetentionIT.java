package com.ai.orange.images;

import static com.ai.orange.db.jooq.Tables.PROJECTS;
import static com.ai.orange.db.jooq.Tables.WORKER_IMAGES;
import static com.ai.orange.harness.container.ContainerTestSupport.docker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ai.orange.TestcontainersConfiguration;
import com.ai.orange.harness.container.ContainerTestSupport;
import com.ai.orange.images.WorkerImage.Variant;
import com.ai.orange.project.ProjectService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Retention removes a planned tag from Docker and marks its row, against the real Docker. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ImageRetentionIT {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        ContainerTestSupport.register(r);
    }

    @Autowired ImageRetention retention;
    @Autowired WorkerImageRepository images;
    @Autowired ProjectService projects;
    @Autowired DSLContext dsl;

    @Test
    void removesThePlannedTag() {
        UUID p = projects.create("ret-" + UUID.randomUUID().toString().substring(0, 8), null).id();
        String tag = "orange-project-" + UUID.randomUUID().toString().substring(0, 8) + ":plain-retention";
        docker("image", "inspect", ContainerTestSupport.image());
        docker("tag", ContainerTestSupport.image(), tag);
        WorkerImage row = images.ensure(p, null, "hash-" + UUID.randomUUID(), Variant.PLAIN, tag, "convention",
                "debian:bookworm-slim", null, List.of());
        images.ready(row.id(), "sha256:abc");
        // An archived project's image nobody used for 8 days.
        dsl.update(PROJECTS).set(PROJECTS.STATUS, "archived").where(PROJECTS.ID.eq(p)).execute();
        dsl.update(WORKER_IMAGES).set(WORKER_IMAGES.LAST_USED_AT, OffsetDateTime.now().minusDays(8))
                .where(WORKER_IMAGES.ID.eq(row.id())).execute();

        // Only the removal step: the prunes would clean the developer's own Docker.
        retention.removeImages();

        assertThat(images.findById(row.id()).orElseThrow().status()).isEqualTo(WorkerImage.REMOVED);
        assertThatThrownBy(() -> docker("image", "inspect", tag)).hasMessageContaining("No such image");
        // The image the tag came from is not a row, so it stays.
        assertThat(docker("image", "inspect", ContainerTestSupport.image())).contains("\"Id\"");
    }
}
