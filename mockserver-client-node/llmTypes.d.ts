/*
 * mockserver
 * http://mock-server.com
 *
 * Copyright (c) 2014 James Bloom
 * Licensed under the Apache License, Version 2.0
 */

/*
 * The types of the LLM builders. They are declared here, apart from llm.d.ts, because there a name
 * such as `Completion` is also a constructor, which index.js does not export: index.d.ts exports
 * these names from here, as types alone.
 */

import { Expectation } from './mockServer';

/** LLM provider whose wire format the mocked response is encoded in. */
export type Provider =
    | 'ANTHROPIC'
    | 'OPENAI'
    | 'OPENAI_RESPONSES'
    | 'GEMINI'
    | 'BEDROCK'
    | 'AZURE_OPENAI'
    | 'OLLAMA';

/** Role of the latest parsed message, used by conversation predicates. */
export type Role = 'USER' | 'ASSISTANT' | 'TOOL' | 'SYSTEM';

/** A delay expressed as a time unit + magnitude (matches the server Delay shape). */
export interface Delay {
    timeUnit: string;
    value: number;
}

/** A single tool/function call the assistant should emit. */
export interface ToolUse {
    withId(id: string): ToolUse;
    withName(name: string): ToolUse;
    /** Accepts a JSON string (as in the Java API) or an object (serialised to JSON). */
    withArguments(args: string | object): ToolUse;
    toJSON(): object;
}

/** Token accounting reported on a completion. */
export interface Usage {
    withInputTokens(inputTokens: number): Usage;
    withOutputTokens(outputTokens: number): Usage;
    toJSON(): object;
}

/** Streaming timing physics: time-to-first-token, throughput, jitter, seed. */
export interface StreamingPhysics {
    withTimeToFirstToken(delay: Delay): StreamingPhysics;
    withTimeToFirstToken(value: number, timeUnit?: string): StreamingPhysics;
    withTokensPerSecond(tokensPerSecond: number): StreamingPhysics;
    withJitter(jitter: number): StreamingPhysics;
    withSeed(seed: number): StreamingPhysics;
    toJSON(): object;
}

/** A log-normal distribution for `completion.generate`: a sample is `median * exp(sigma * z)`, at least `min`. */
export interface LogNormal {
    /** Greater than 0 and at most 100000. */
    withMedian(median: number): LogNormal;
    /** At least 0; 0 always gives the median. */
    withSigma(sigma: number): LogNormal;
    /** Lowest value a sample can take (0 to 100000); the server uses 1 when unset. */
    withMin(min: number): LogNormal;
    toJSON(): object;
}

/** Time-to-first-token for a generated completion: `baseMs + msPerKiloInputTokens * inputTokens / 1000`, jittered. */
export interface Ttft {
    withBaseMs(baseMs: number): Ttft;
    withMsPerKiloInputTokens(msPerKiloInputTokens: number): Ttft;
    withJitter(jitter: number): Ttft;
    toJSON(): object;
}

/** Generates each completion from distributions instead of a fixed text (`completion.generate`). */
export interface CompletionGeneration {
    withOutputTokens(outputTokens: LogNormal): CompletionGeneration;
    /** The median and min must be at most 10000. */
    withTokensPerSecond(tokensPerSecond: LogNormal): CompletionGeneration;
    withTtft(ttft: Ttft): CompletionGeneration;
    /** Combined with a per-request seed, so a run is reproducible yet distinct requests vary. */
    withSeed(seed: number): CompletionGeneration;
    toJSON(): object;
}

/** A mocked LLM completion (chat/completion response). */
export interface Completion {
    withText(text: string): Completion;
    withToolCall(toolCall: ToolUse): Completion;
    withToolCalls(toolCalls: ToolUse[]): Completion;
    withToolCalls(...toolCalls: ToolUse[]): Completion;
    withStopReason(stopReason: string): Completion;
    withUsage(usage: Usage): Completion;
    withStreaming(streaming: boolean): Completion;
    streaming(): Completion;
    withStreamingPhysics(physics: StreamingPhysics): Completion;
    /** Accepts a JSON-schema string (as in the Java API) or an object. */
    withOutputSchema(outputSchema: string | object): Completion;
    withModel(model: string): Completion;
    /** Generate text, usage and streaming physics per request; with a non-blank outputSchema the generated text is a schema-valid JSON document, and the server rejects a schema with no string field that can carry generated text. */
    withGenerate(generate: CompletionGeneration): Completion;
    toJSON(): object;
}

/** A mocked embedding response. */
export interface EmbeddingResponse {
    withDimensions(dimensions: number): EmbeddingResponse;
    withDeterministicFromInput(deterministicFromInput: boolean): EmbeddingResponse;
    withSeed(seed: number): EmbeddingResponse;
    toJSON(): object;
}

/** Describes where the per-session isolation key is read from. */
export interface IsolationSource {
    kind: string;
    name: string;
    encode(): string;
}

/** Builder for a single completion or embedding mock. */
export interface LlmMockBuilder {
    withProvider(provider: Provider): LlmMockBuilder;
    withModel(model: string): LlmMockBuilder;
    respondingWith(response: Completion | EmbeddingResponse): LlmMockBuilder;
    build(): Expectation;
    applyTo(client: { mockWithLLM(expectation: Expectation): unknown }): unknown;
}

/** Builder for a single turn within a multi-turn conversation. */
export interface TurnBuilder {
    whenTurnIndex(n: number): TurnBuilder;
    whenLatestMessageContains(text: string): TurnBuilder;
    whenLatestMessageMatches(regex: RegExp | string): TurnBuilder;
    whenLatestMessageRole(role: Role): TurnBuilder;
    whenContainsToolResultFor(toolName: string): TurnBuilder;
    whenSemanticMatch(expectedMeaning: string): TurnBuilder;
    withNormalization(normalization: object): TurnBuilder;
    withChaos(chaos: object): TurnBuilder;
    respondingWith(completion: Completion): TurnBuilder;
    turn(): TurnBuilder;
    andThen(): LlmConversationBuilder;
    build(): Expectation[];
    applyTo(client: { mockWithLLM(expectations: Expectation[]): unknown }): unknown;
}

/** Builder for a multi-turn conversation with scenario-based state advancement. */
export interface LlmConversationBuilder {
    withPath(path: string): LlmConversationBuilder;
    withProvider(provider: Provider): LlmConversationBuilder;
    withModel(model: string): LlmConversationBuilder;
    isolateBy(source: IsolationSource): LlmConversationBuilder;
    turn(): TurnBuilder;
    build(): Expectation[];
    applyTo(client: { mockWithLLM(expectations: Expectation[]): unknown }): unknown;
}

/** Builder for provider failover/retry scenarios. */
export interface LlmFailoverBuilder {
    withPath(path: string): LlmFailoverBuilder;
    withProvider(provider: Provider): LlmFailoverBuilder;
    withModel(model: string): LlmFailoverBuilder;
    failWith(statusCode: number): LlmFailoverBuilder;
    failWith(statusCode: number, errorBody: string): LlmFailoverBuilder;
    failWith(statusCode: number, count: number): LlmFailoverBuilder;
    thenRespondWith(completion: Completion): LlmFailoverBuilder;
    getFailureCount(): number;
    build(): Expectation[];
    applyTo(client: { mockWithLLM(expectations: Expectation[]): unknown }): unknown;
}

/** The builder factories and the two enums, without the constructors: the type of a client's `llm` property. */
export interface Llm {
    Provider: { [K in Provider]: K };
    Role: { [K in Role]: K };

    llmMock(path: string): LlmMockBuilder;
    conversation(): LlmConversationBuilder;
    llmFailover(): LlmFailoverBuilder;

    completion(): Completion;
    toolUse(name: string): ToolUse;
    usage(): Usage;
    inputTokens(n: number): Usage;
    outputTokens(n: number): Usage;
    streamingPhysics(): StreamingPhysics;
    tokensPerSecond(n: number): StreamingPhysics;
    jitter(j: number): StreamingPhysics;
    timeToFirstToken(value: number, timeUnit?: string): Delay;
    generation(): CompletionGeneration;
    logNormal(): LogNormal;
    ttft(): Ttft;
    embedding(): EmbeddingResponse;

    header(name: string): IsolationSource;
    queryParameter(name: string): IsolationSource;
    cookie(name: string): IsolationSource;

    defaultErrorBody(statusCode: number): string;
}
