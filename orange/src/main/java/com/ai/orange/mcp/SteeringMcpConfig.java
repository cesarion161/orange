package com.ai.orange.mcp;

import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.brief.BriefLinks;
import com.ai.orange.brief.BriefService;
import com.ai.orange.brief.MilestoneTracks;
import com.ai.orange.chat.ChatActions;
import com.ai.orange.chat.ChatRepository;
import com.ai.orange.chat.SteeringAudit;
import com.ai.orange.deploy.DeployService;
import com.ai.orange.evidence.EvidenceRepository;
import com.ai.orange.planner.PlanRepository;
import com.ai.orange.planner.PlanService;
import com.ai.orange.project.Conventions;
import com.ai.orange.project.ProjectCreation;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.project.ProjectService;
import com.ai.orange.project.SpaceRepository;
import com.ai.orange.project.SpaceService;
import com.ai.orange.run.DeployHold;
import com.ai.orange.run.RunEventRepository;
import com.ai.orange.run.RunRepository;
import com.ai.orange.run.SchedulerPause;
import com.ai.orange.run.TaskCancellation;
import com.ai.orange.session.SessionRepository;
import com.ai.orange.status.StatusService;
import com.ai.orange.task.TaskEventRepository;
import com.ai.orange.task.TaskRepository;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The steering MCP endpoint, {@code /mcp/steering} (project-space spec §10): the user's own
 * Claude Code sessions and chat runs talk to orange here. Stateless like the worker endpoint;
 * authenticated by the API token ({@link com.ai.orange.config.ApiToken}) when one is configured,
 * or by a running chat run's own token. Who called rides into the handlers as a
 * {@link SteeringCaller} ({@link SteeringCaller#of}): the user, or the user through a chat.
 */
@Configuration
public class SteeringMcpConfig {

    public static final String PATH = "/mcp/steering";

    @Bean
    HttpServletStatelessServerTransport steeringMcpTransport(McpJsonMapper workerMcpJsonMapper) {
        return HttpServletStatelessServerTransport.builder()
                .jsonMapper(workerMcpJsonMapper)
                .messageEndpoint(PATH)
                .contextExtractor(request -> {
                    Object caller = request.getAttribute(SteeringCaller.ATTRIBUTE);
                    return caller == null ? McpTransportContext.EMPTY
                            : McpTransportContext.create(Map.of(SteeringCaller.KEY, caller));
                })
                .build();
    }

    @Bean
    SteeringTools.Tasks steeringTaskTools(PlanService planService, PlanRepository plans, StatusService status,
                                          TaskRepository tasks, TaskEventRepository taskEvents, RunRepository runs,
                                          RunEventRepository runEvents, EvidenceRepository evidence,
                                          AttentionRepository attentionItems, TaskCancellation cancellation,
                                          SchedulerPause pause, DeployHold hold, ProjectCreation creation,
                                          MilestoneTracks milestones,
                                          SpaceRepository spaceItems, DeployService deploys) {
        return new SteeringTools.Tasks(planService, plans, status, tasks, taskEvents, runs, runEvents, evidence,
                attentionItems, cancellation, pause, hold, creation, milestones, spaceItems, deploys);
    }

    @Bean
    SteeringTools steeringTools(ProjectService projectService, ProjectRepository projects, SpaceService space,
                                Conventions conventions, AttentionService attention, SessionRepository sessions,
                                BriefService briefs, BriefLinks links, SteeringTools.Tasks steeringTaskTools,
                                McpJsonMapper workerMcpJsonMapper, ChatActions chatActions, ChatRepository chats,
                                SteeringAudit audit) {
        return new SteeringTools(projectService, projects, space, conventions, attention, sessions, briefs, links,
                steeringTaskTools, workerMcpJsonMapper, chatActions, chats, audit);
    }

    @Bean(destroyMethod = "close")
    McpStatelessSyncServer steeringMcpServer(
            @Qualifier("steeringMcpTransport") HttpServletStatelessServerTransport steeringMcpTransport,
            SteeringTools steeringTools, McpJsonMapper workerMcpJsonMapper) {
        return McpServer.sync(steeringMcpTransport)
                .serverInfo("orange-steering", "1")
                .jsonMapper(workerMcpJsonMapper)
                .tools(steeringTools.specifications())
                .build();
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> steeringMcpServlet(
            @Qualifier("steeringMcpTransport") HttpServletStatelessServerTransport steeringMcpTransport) {
        ServletRegistrationBean<HttpServletStatelessServerTransport> bean =
                new ServletRegistrationBean<>(steeringMcpTransport, PATH);
        bean.setName("orangeSteeringMcp");
        return bean;
    }
}
