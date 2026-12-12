package com.ai.orange.evidence;

import static com.ai.orange.db.jooq.Tables.EVIDENCE_TRIALS;

import com.ai.orange.db.jooq.tables.records.EvidenceTrialsRecord;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.springframework.stereotype.Repository;

@Repository
public class EvidenceTrialRepository {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DSLContext dsl;

    public EvidenceTrialRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Starts a trial; empty when this project, repo and head was already tried. */
    public Optional<EvidenceTrial> insert(UUID projectId, UUID repoId, String headSha, List<String> commands,
                                          UUID runId) {
        return dsl.insertInto(EVIDENCE_TRIALS)
                .set(EVIDENCE_TRIALS.PROJECT_ID, projectId)
                .set(EVIDENCE_TRIALS.REPO_ID, repoId)
                .set(EVIDENCE_TRIALS.HEAD_SHA, headSha)
                .set(EVIDENCE_TRIALS.COMMANDS, json(commands))
                .set(EVIDENCE_TRIALS.RESULT, EvidenceTrial.RUNNING)
                .set(EVIDENCE_TRIALS.RUN_ID, runId)
                .onConflictDoNothing()
                .returning().fetchOptional().map(EvidenceTrialRepository::toDomain);
    }

    public void finish(UUID id, String result, String outputTail) {
        dsl.update(EVIDENCE_TRIALS)
                .set(EVIDENCE_TRIALS.RESULT, result)
                .set(EVIDENCE_TRIALS.OUTPUT_TAIL, outputTail)
                .where(EVIDENCE_TRIALS.ID.eq(id)).execute();
    }

    /** The newest trial of a repo of a project. */
    public Optional<EvidenceTrial> latest(UUID projectId, UUID repoId) {
        return dsl.selectFrom(EVIDENCE_TRIALS)
                .where(EVIDENCE_TRIALS.PROJECT_ID.eq(projectId).and(EVIDENCE_TRIALS.REPO_ID.eq(repoId)))
                .orderBy(EVIDENCE_TRIALS.CREATED_AT.desc(), EVIDENCE_TRIALS.ID.desc())
                .limit(1).fetchOptional().map(EvidenceTrialRepository::toDomain);
    }

    private static JSONB json(List<String> commands) {
        try {
            return JSONB.jsonb(JSON.writeValueAsString(commands));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("commands cannot be written", e);
        }
    }

    private static EvidenceTrial toDomain(EvidenceTrialsRecord r) {
        List<String> commands;
        try {
            commands = JSON.readValue(r.getCommands().data(),
                    JSON.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable commands of trial " + r.getId(), e);
        }
        return new EvidenceTrial(r.getId(), r.getProjectId(), r.getRepoId(), r.getHeadSha(), commands,
                r.getResult(), r.getOutputTail(), r.getRunId(), r.getCreatedAt());
    }
}
