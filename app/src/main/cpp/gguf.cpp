#include <jni.h>
#include "chat.h"
#include "log.h"
#include "sampling.h"
#include "llama-cpp.h"
#include <algorithm>
#include <mutex>

namespace {
// Byte arrays preserve standard UTF-8, including non-BMP characters, across JNI.
std::string bytes(JNIEnv *env, jbyteArray data) {
    std::string result(env->GetArrayLength(data), '\0');
    env->GetByteArrayRegion(data, 0, result.size(), reinterpret_cast<jbyte *>(result.data()));
    return result;
}

jbyteArray encode(JNIEnv *env, const std::string &text) {
    auto data = env->NewByteArray(text.size());
    if (data) env->SetByteArrayRegion(data, 0, text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return data;
}

struct Generation {
    common_chat_session chat;
    std::unique_ptr<common_sampler, decltype(&common_sampler_free)> sampler{nullptr, common_sampler_free};
    llama_tokens prompt;
    size_t offset = 0;
    int remaining;
    common_chat_input pending;
};

// The model library owns one handle. Kotlin serializes generation and release.
struct Engine {
    llama_model_ptr model;
    llama_context_ptr ctx;
    common_chat_templates_ptr templates;
    std::unique_ptr<Generation> turn;
    common_json config;

    explicit Engine(const common_json &options) : config(options) {
        static std::once_flag init;
        std::call_once(init, [] {
            // Keep prompt fragments and model output out of system logs.
            common_log_set_verbosity_thold(LOG_LEVEL_ERROR);
            llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
            llama_backend_init();
        });
        auto mp = llama_model_default_params();
        mp.n_gpu_layers = 0;
        model.reset(llama_model_load_from_file(config.at("path").get<std::string>().c_str(), mp));
        if (!model) throw std::runtime_error("Cannot load GGUF. Check model format and free memory.");
        if (!llama_model_chat_template(model.get(), nullptr)) {
            throw std::runtime_error("Choose an instruct GGUF with an embedded chat template.");
        }
        templates = common_chat_templates_init(model.get(), "");
        auto cp = llama_context_default_params();
        cp.n_ctx = config.at("context").get<int>();
        cp.n_batch = cp.n_ubatch = config.at("batch").get<int>();
        cp.n_threads = cp.n_threads_batch = config.at("threads").get<int>();
        ctx.reset(llama_init_from_model(model.get(), cp));
        if (!ctx) throw std::runtime_error("Cannot allocate model context. Try a smaller context or model.");
    }

    void start(const common_json &request) {
        turn.reset();
        llama_memory_clear(llama_get_memory(ctx.get()), true);
        common_chat_templates_inputs inputs;
        inputs.enable_thinking = false;
        // ClosePaw sends the goal, memory and screen observation as separate
        // user items. Strict templates (e.g. Gemma 3) require alternating turns.
        // Combine adjacent plain text only, preserving each tool call and result.
        for (auto &msg : common_chat_msgs_parse_oaicompat(request.at("messages"))) {
            if (!inputs.messages.empty() && msg.role != "tool") {
                auto &last = inputs.messages.back();
                if (last.role == msg.role && last.tool_calls.empty() && msg.tool_calls.empty() &&
                    last.content_parts.empty() && msg.content_parts.empty()) {
                    last.content += "\n\n" + msg.content;
                    continue;
                }
            }
            inputs.messages.push_back(std::move(msg));
        }
        inputs.tools = common_chat_tools_parse_oaicompat(request.at("tools"));
        auto next = std::make_unique<Generation>();
        const auto *vocab = llama_model_get_vocab(model.get());
        next->chat = common_chat_session(templates.get(), vocab, inputs);
        for (const auto &part : next->chat.prompt().parts) {
            auto tokens = common_tokenize(vocab, part.text, next->prompt.empty(), !part.is_input);
            next->prompt.insert(next->prompt.end(), tokens.begin(), tokens.end());
        }
        if (next->prompt.empty()) throw std::runtime_error("Empty model prompt");
        next->remaining = request.at("limit").get<int>();
        if (next->prompt.size() + next->remaining > llama_n_ctx(ctx.get())) {
            throw std::length_error("Local context exceeded. Increase context size or reduce output tokens.");
        }
        common_params_sampling params;
        params.temp = config.at("temperature").get<float>();
        params.top_p = config.at("topP").get<float>();
        params.min_p = config.at("minP").get<float>();
        params.top_k = config.at("topK").get<int>();
        params.penalty_repeat = config.at("repeat").get<float>();
        params.penalty_freq = config.at("frequency").get<float>();
        params.penalty_present = config.at("presence").get<float>();
        params.seed = config.at("seed").get<int>();
        next->chat.apply_sampling(params);
        next->sampler.reset(common_sampler_init(model.get(), params));
        if (!next->sampler) throw std::runtime_error("Cannot create sampler for this template.");
        turn = std::move(next);
    }

    void decode(llama_token *tokens, int count) {
        if (llama_decode(ctx.get(), llama_batch_get_one(tokens, count)) != 0) {
            throw std::runtime_error("Local decode failed. Try a smaller batch or context.");
        }
    }

    // Return to Kotlin at each batch/token for cooperative cancellation. Only
    // the final parsed message can dispatch a tool, never a partial argument.
    std::string step() {
        if (!turn) throw std::runtime_error("No active generation");
        auto &g = *turn;
        if (g.offset < g.prompt.size()) {
            auto n = std::min<size_t>(llama_n_batch(ctx.get()), g.prompt.size() - g.offset);
            decode(g.prompt.data() + g.offset, n);
            g.offset += n;
            return {};
        }
        auto token = common_sampler_sample(g.sampler.get(), ctx.get(), -1);
        auto *vocab = llama_model_get_vocab(model.get());
        bool done = llama_vocab_is_eog(vocab, token);
        if (!done) {
            common_sampler_accept(g.sampler.get(), token, true);
            g.pending.append(common_token_to_piece(vocab, token, true), token);
            --g.remaining;
            bool possibleStop = false;
            for (const auto &stop : g.chat.additional_stops()) {
                if (stop.empty()) continue;
                auto at = g.pending.text.find(stop);
                if (at != std::string::npos) {
                    g.pending.truncate(at);
                    done = true;
                    break;
                }
                for (size_t n = 1; n < stop.size() && n <= g.pending.size(); ++n) {
                    if (g.pending.text.compare(g.pending.size() - n, n, stop, 0, n) == 0) possibleStop = true;
                }
            }
            if (!done && g.remaining > 0) {
                decode(&token, 1);
                if (possibleStop || g.pending.size() < 8) return {};
                const auto &msg = g.chat.feed(g.pending);
                g.pending = {};
                return common_json{{"partial", msg.content}}.dump_safe();
            }
        }
        auto result = g.chat.finish(g.pending);
        if (!done && !result.tool_calls.empty()) {
            throw std::runtime_error("Tool call reached the output limit. Increase output tokens.");
        }
        auto json = result.to_json_oaicompat().dump_safe();
        turn.reset();
        return json;
    }
};
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_ai_closepaw_llm_GgufNative_open(JNIEnv *env, jobject, jbyteArray config) {
    try {
        return reinterpret_cast<jlong>(new Engine(common_json::parse(bytes(env, config))));
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_ai_closepaw_llm_GgufNative_start(JNIEnv *env, jobject, jlong handle, jbyteArray request) {
    try {
        reinterpret_cast<Engine *>(handle)->start(common_json::parse(bytes(env, request)));
    } catch (const std::length_error &e) {
        env->ThrowNew(env->FindClass("java/lang/IndexOutOfBoundsException"), e.what());
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ai_closepaw_llm_GgufNative_step(JNIEnv *env, jobject, jlong handle) {
    try {
        auto result = reinterpret_cast<Engine *>(handle)->step();
        return result.empty() ? nullptr : encode(env, result);
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_ai_closepaw_llm_GgufNative_close(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Engine *>(handle);
}
