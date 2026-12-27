// OpenAI Codex rust-v0.180.0 user-input/src/resolved_user_input.rs.
// Resolve user-selected paths once and preserve the original ordering.
import type { UserInput } from "@codex-v2/UserInput";
import type { Requests } from "../system.ts";
import type { Content } from "../types.ts";
import { modelInfo } from "../assets.ts";
import { errorText } from "../types.ts";
import { text } from "./context.ts";

export async function resolveContent(
  system: Requests,
  modelName: string,
  input: UserInput[],
  signal: AbortSignal,
  settings?: import("../types.ts").Settings,
) {
  const model = modelInfo(modelName, settings);
  const content: Content[] = [];
  const kinds: string[] = [];
  let images = 0,
    audio = 0;
  function push(part: Content, kind: string) {
    content.push(part);
    kinds.push(kind);
  }
  for (const item of input) {
    signal.throwIfAborted();
    if (item.type === "text") {
      push(text(item.text), "user.text");
      continue;
    }
    if (item.type === "mention" || item.type === "skill") continue;
    const sound = item.type === "audio" || item.type === "localAudio";
    const category = sound ? "audio" : "image";
    const number = sound ? ++audio : ++images;
    const selected = "detail" in item ? item.detail : undefined;
    const detail = model.supports_image_detail_original
      ? "original"
      : !selected || selected === "original"
        ? "high"
        : selected;
    const file = "fileId" in item ? item.fileId : undefined;
    let url = "url" in item ? item.url : undefined;
    const local = "path" in item;
    let invalid = false;
    if (local) {
      try {
        const data = await system.call<{ url?: string; omitted?: boolean }>(
          sound ? "audio/read" : "image/read",
          {
            path: item.path,
            detail: sound ? undefined : detail,
            user_input: true,
          },
          signal,
        );
        url = data.url;
        invalid = !!data.omitted;
      } catch (e) {
        signal.throwIfAborted();
        const error = errorText(e);
        if (
          !sound &&
          /unsupported image|decod(e|ing)|invalid image/i.test(error)
        )
          invalid = true;
        else {
          const path = "`" + item.path + "`";
          push(
            text(
              error === "unsupported audio format"
                ? "Codex cannot attach audio at " +
                    path +
                    ": unsupported audio format; use wav, mp3, m4a, webm, or ogg."
                : "Codex could not read the local " +
                    category +
                    " at " +
                    path +
                    ": " +
                    error,
            ),
            "user." + category + "_preparation_error",
          );
          continue;
        }
      }
      push(
        text(
          "<" +
            category +
            " name=[" +
            (sound ? "Audio" : "Image") +
            " #" +
            number +
            '] path="' +
            item.path +
            '">',
        ),
        category + "s.wrapper",
      );
    }
    if (invalid)
      push(
        text("image content omitted because it could not be processed"),
        "images.preparation_error",
      );
    else if (!model.input_modalities.includes(category))
      push(
        text(
          category +
            " content omitted because you do not support " +
            category +
            " input",
        ),
        category + "s.unsupported",
      );
    else if (sound)
      push(
        file
          ? { type: "input_audio", file_id: file }
          : { type: "input_audio", audio_url: url! },
        "user.audio",
      );
    else
      push(
        file
          ? { type: "input_image", file_id: file, detail: selected ?? "high" }
          : { type: "input_image", image_url: url!, detail },
        "user.image",
      );
    if (local) push(text("</" + category + ">"), category + "s.wrapper");
  }
  return { content, kinds };
}
