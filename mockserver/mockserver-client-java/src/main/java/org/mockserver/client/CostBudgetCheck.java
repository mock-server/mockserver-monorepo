package org.mockserver.client;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;

import static org.mockserver.client.AgentRunCheck.OBJECT_MAPPER;
import static org.mockserver.client.AgentRunCheck.putIfSet;

/**
 * What {@link MockServerClient#verifyCostBudget(CostBudgetCheck)} totals: the list-price cost of the recorded model
 * calls. Only the fields you set are sent.
 */
public final class CostBudgetCheck {

    private String provider;
    private BigDecimal maxCostUsd;
    private String model;
    private String path;
    private AgentRun run;

    public static CostBudgetCheck costBudgetCheck() {
        return new CostBudgetCheck();
    }

    public CostBudgetCheck withProvider(String provider) {
        this.provider = provider;
        return this;
    }

    public CostBudgetCheck withMaxCostUsd(BigDecimal maxCostUsd) {
        this.maxCostUsd = maxCostUsd;
        return this;
    }

    /**
     * The model to price every response at, instead of the model each request names.
     */
    public CostBudgetCheck withModel(String model) {
        this.model = model;
        return this;
    }

    /**
     * Only model calls whose path matches this, exactly or as a regex, as {@code /mockserver/retrieve} matches a path.
     */
    public CostBudgetCheck withPath(String path) {
        this.path = path;
        return this;
    }

    public CostBudgetCheck withRun(AgentRun run) {
        this.run = run;
        return this;
    }

    public String toJson() {
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        putIfSet(node, "provider", provider);
        if (maxCostUsd != null) {
            node.put("maxCostUsd", maxCostUsd);
        }
        putIfSet(node, "model", model);
        putIfSet(node, "path", path);
        if (run != null) {
            node.set("run", run.toJson(OBJECT_MAPPER));
        }
        return node.toString();
    }

    @Override
    public String toString() {
        return toJson();
    }
}
