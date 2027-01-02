package org.mockserver.client;

import java.math.BigDecimal;
import java.util.List;

/**
 * What the recorded run did, as an {@link AgentRunVerdict} reports it.
 *
 * @param modelCalls    how many model calls the run made
 * @param toolCallCount how many tool calls it made
 * @param toolCalls     the tools called, in order
 * @param costUsd       the most the model calls cost at list prices, or {@code null} when no cost was found
 * @param costLowUsd    the least they cost, or {@code null}
 * @param priceSource   where the prices came from, or {@code null}
 * @param pricesAsOf    when the prices were last updated, or {@code null}
 */
public record AgentRunObserved(Integer modelCalls, Integer toolCallCount, List<String> toolCalls, BigDecimal costUsd, BigDecimal costLowUsd,
                               String priceSource, String pricesAsOf) {
}
