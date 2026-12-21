//! `completion.generate` (probabilistic completion generation) against the
//! server schema's wire shape (`httpLlmResponse.json`).

use mockserver_client::llm::{completion, generation, llm_mock, log_normal, ttft, Provider};
use mockserver_client::{
    Expectation, LlmCompletion, LlmCompletionGeneration, LlmLogNormal, LlmTtft,
};
use serde_json::{json, Value};

fn schema_generate() -> Value {
    json!({
        "outputTokens": { "median": 250, "sigma": 0.8, "min": 16 },
        "tokensPerSecond": { "median": 60, "sigma": 0.15, "min": 5 },
        "ttft": { "baseMs": 120, "msPerKiloInputTokens": 85, "jitter": 0.25 },
        "seed": 42
    })
}

#[test]
fn builder_serialises_generate_to_schema_form() {
    let expectation = llm_mock("/v1/chat/completions")
        .with_provider(Provider::OPENAI)
        .responding_with(
            completion().streaming().with_generate(
                generation()
                    .with_output_tokens(
                        log_normal()
                            .with_median(250.0)
                            .with_sigma(0.8)
                            .with_min(16.0),
                    )
                    .with_tokens_per_second(
                        log_normal()
                            .with_median(60.0)
                            .with_sigma(0.15)
                            .with_min(5.0),
                    )
                    .with_ttft(
                        ttft()
                            .with_base_ms(120.0)
                            .with_ms_per_kilo_input_tokens(85.0)
                            .with_jitter(0.25),
                    )
                    .with_seed(42),
            ),
        )
        .build();

    assert_eq!(
        expectation["httpLlmResponse"]["completion"],
        json!({ "streaming": true, "generate": schema_generate() })
    );
}

#[test]
fn builder_keeps_zero_values_and_omits_unset_fields() {
    let expectation = llm_mock("/v1/chat/completions")
        .responding_with(
            completion().with_text("ignored").with_generate(
                generation()
                    .with_output_tokens(log_normal().with_median(512.0).with_sigma(0.0))
                    .with_ttft(ttft().with_base_ms(0.0))
                    .with_seed(0),
            ),
        )
        .build();

    assert_eq!(
        expectation["httpLlmResponse"]["completion"],
        json!({
            "text": "ignored",
            "generate": { "outputTokens": { "median": 512, "sigma": 0 }, "ttft": { "baseMs": 0 }, "seed": 0 }
        })
    );

    let plain = llm_mock("/v1/chat/completions")
        .responding_with(completion().with_text("x"))
        .build();
    assert_eq!(
        plain["httpLlmResponse"]["completion"],
        json!({ "text": "x" })
    );
}

#[test]
fn model_deserialises_schema_form_into_typed_fields() {
    let parsed: LlmCompletion =
        serde_json::from_value(json!({ "streaming": true, "generate": schema_generate() }))
            .unwrap();
    let generate = parsed.generate.expect("generate");

    assert_eq!(
        generate,
        LlmCompletionGeneration {
            output_tokens: Some(LlmLogNormal {
                median: Some(250.0),
                sigma: Some(0.8),
                min: Some(16.0),
                ..Default::default()
            }),
            tokens_per_second: Some(LlmLogNormal {
                median: Some(60.0),
                sigma: Some(0.15),
                min: Some(5.0),
                ..Default::default()
            }),
            ttft: Some(LlmTtft {
                base_ms: Some(120.0),
                ms_per_kilo_input_tokens: Some(85.0),
                jitter: Some(0.25),
                ..Default::default()
            }),
            seed: Some(42),
            ..Default::default()
        }
    );
    assert!(
        parsed.extra.is_empty(),
        "generate must not fall into extra: {:?}",
        parsed.extra
    );
}

#[test]
fn expectation_round_trips_generate_exactly() {
    let input = json!({
        "httpRequest": { "method": "POST", "path": "/v1/chat/completions" },
        "httpLlmResponse": {
            "provider": "OPENAI",
            "completion": { "streaming": true, "generate": schema_generate() }
        }
    });
    let expectation: Expectation = serde_json::from_value(input.clone()).unwrap();
    let output = serde_json::to_value(&expectation).unwrap();

    assert_eq!(output["httpLlmResponse"], input["httpLlmResponse"]);
}

#[test]
fn model_serialises_fractional_and_java_double_forms() {
    let parsed: LlmCompletion = serde_json::from_value(json!({
        "generate": { "outputTokens": { "median": 250.0, "sigma": 0.7 }, "ttft": { "baseMs": 12.5 } }
    }))
    .unwrap();

    assert_eq!(
        serde_json::to_value(&parsed).unwrap(),
        json!({ "generate": { "outputTokens": { "median": 250, "sigma": 0.7 }, "ttft": { "baseMs": 12.5 } } })
    );
}

#[test]
fn model_preserves_unknown_generate_fields() {
    let input =
        json!({ "generate": { "seed": 1, "futureField": "x", "ttft": { "futureTtft": 3 } } });
    let parsed: LlmCompletion = serde_json::from_value(input.clone()).unwrap();

    assert_eq!(serde_json::to_value(&parsed).unwrap(), input);
}

#[test]
#[should_panic(expected = "median must be > 0")]
fn median_must_be_positive() {
    log_normal().with_median(0.0);
}

#[test]
#[should_panic(expected = "median must be > 0")]
fn median_must_not_exceed_max() {
    log_normal().with_median(100_001.0);
}

#[test]
#[should_panic(expected = "sigma must be a finite number")]
fn sigma_must_be_finite() {
    log_normal().with_sigma(f64::INFINITY);
}

#[test]
#[should_panic(expected = "min must be >= 0")]
fn min_must_be_non_negative() {
    log_normal().with_min(-1.0);
}

#[test]
#[should_panic(expected = "base_ms must be >= 0")]
fn base_ms_must_not_exceed_max() {
    ttft().with_base_ms(1_000_001.0);
}

#[test]
#[should_panic(expected = "ms_per_kilo_input_tokens must be >= 0")]
fn ms_per_kilo_must_be_non_negative() {
    ttft().with_ms_per_kilo_input_tokens(-1.0);
}

#[test]
#[should_panic(expected = "jitter must be between")]
fn ttft_jitter_must_be_at_most_one() {
    ttft().with_jitter(1.1);
}

#[test]
#[should_panic(expected = "tokens_per_second median and min must be <= 10000")]
fn tokens_per_second_median_is_capped() {
    generation().with_tokens_per_second(log_normal().with_median(10_001.0));
}

#[test]
#[should_panic(expected = "tokens_per_second median and min must be <= 10000")]
fn tokens_per_second_min_is_capped() {
    generation().with_tokens_per_second(log_normal().with_min(10_001.0));
}

#[test]
fn boundary_values_are_accepted() {
    log_normal()
        .with_median(100_000.0)
        .with_sigma(0.0)
        .with_min(0.0);
    ttft()
        .with_base_ms(1_000_000.0)
        .with_ms_per_kilo_input_tokens(0.0)
        .with_jitter(1.0);
    generation().with_tokens_per_second(log_normal().with_median(10_000.0).with_min(10_000.0));
}
