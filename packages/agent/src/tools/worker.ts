// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/code-mode-runtime/src/
// runtime/{globals,callbacks,timers}.rs (Apache-2.0). Untrusted JavaScript is
// parsed only by the WASM interpreter. No Node vm, eval, file or module loader.
import { parentPort, workerData } from "node:worker_threads";
import { newQuickJSWASMModuleFromVariant } from "quickjs-emscripten-core";
import variant from "@jitl/quickjs-singlefile-cjs-release-sync";
import { errorText } from "../types.ts";

declare const CODEX_CELL_HELPERS: string;
const port = parentPort!;
const prelude = String.raw`(function(send, catalog, values){
 "use strict";
 const pending=new Map(), timers=new Map(), state=new Map(values);
 let sequence=0;
 const emit=message=>send(JSON.stringify(message));
 function call(method,name,input) {
   return new Promise((resolve,reject)=>{
     const id=++sequence;
     pending.set(id,{resolve,reject});
     emit({method,id,name,input});
   });
 }
 const tools=Object.create(null);
 for(const spec of catalog){
    tools[spec.name]=(data)=>call("invoke",spec.name,data??{});
 }
 const stringify=v=>typeof v==="object"&&v!==null?JSON.stringify(v)??String(v):String(v);
 const text=(value)=>emit({method:"text",text:stringify(value)});
 const media=(method,value,detail)=>{
    const key=method+"_url";
    const expected=method+" expects a non-empty "+method+" URL string, an object with "+key+(method==="image"?" and optional detail":"")+", or a raw MCP "+method+" block";
    let url;
    if(typeof value==="string")url=value;
    else if(value&&typeof value==="object"&&!Array.isArray(value)){
      if(value[key]!==undefined){
        url=value[key];
        detail??=value.detail;
      }else{
        if(typeof value.type!=="string")throw expected;
        if(value.type!==method)throw method+" only accepts MCP "+method+' blocks, got "'+value.type+'"';
        if(typeof value.data!=="string"||!value.data)throw method+" expected MCP "+method+" data";
        const mime=value.mimeType??value.mime_type;
        url=/^data:/i.test(value.data)?value.data:"data:"+(typeof mime==="string"&&mime?mime:"application/octet-stream")+";base64,"+value.data;
        detail??=value._meta?.["codex/imageDetail"];
      }
    }
    if(typeof url!=="string"||!url)throw expected;
    if(method==="image"&&/^https?:/i.test(url))throw "Tool call failed: remote image URLs are not supported in tool outputs. Pass a base64 data URI instead";
    const valid=method==="image"?/^data:(?:image\/(?:jpe?g|png|gif|webp)|application\/octet-stream);base64,[a-zA-Z0-9+/]+={0,2}$/i:/^data:(?:audio\/[\w.+-]+|application\/octet-stream);base64,[a-zA-Z0-9+/]+={0,2}$/i;
    if(!valid.test(url))throw "Tool call failed: invalid "+method+" output. Pass a base64 data URI instead";
    if(method==="image"){
       if(detail!=null&&typeof detail!=="string")throw "image detail must be a string when provided";
       detail=(detail??"high").toLowerCase();
       if(!["auto","low","high","original"].includes(detail))throw "image detail must be one of: auto, low, high, original";
    }
    emit({method,url,detail});
 };
 const image=(value,detail)=>media("image",value,detail);
 const audio=value=>media("audio",value);
 const generatedImage=value=>{
    if(!value||typeof value!=="object")throw "generatedImage expects an image generation result object";
    const hint=value.output_hint;
    if(hint!==undefined&&typeof hint!=="string")throw "generatedImage output_hint must be a string when provided";
    image(value);
    if(hint!==undefined)text(hint);
 };
 const content=value=>{
    switch(value?.type){
      case "image":return image(value);
      case "audio":return audio(value);
      case "text":
        if(value._meta?.["codex/encryptedContent"]===true)throw "content cannot emit encrypted MCP text";
        if(typeof value.text==="string")return text(value.text);
        break;
      case "resource": case "resource_link":return text(value);
    }
    throw "content expects one MCP ContentBlock";
 };
 Object.assign(globalThis,{
   ALL_TOOLS:catalog,tools,text,image,audio,generatedImage,content,
   notify:value=>emit({method:"notify",text:stringify(value)}),
   store:(key,value)=>{
      if(typeof key!=="string")throw Error("store key must be a string");
      const json=JSON.stringify(value);
      if(typeof json!=="string"||json.length>1048576)throw Error("store value invalid or too large");
      state.set(key,json);emit({method:"store",key,json});
   },
   load:key=>state.has(key)?JSON.parse(state.get(key)):undefined,
   exit:()=>{emit({method:"exit"});throw Error("cell exited")},
   yield_control:()=>call("yield"),
   setTimeout:(fn,delay=0)=>{
      if(typeof fn!=="function")throw Error("callback must be a function");
      const id=++sequence;
      timers.set(id,fn);
      emit({method:"timer",id,delay:Number(delay)});
      return id;
   },
   clearTimeout:id=>{timers.delete(id);emit({method:"clear",id})},
 });
 delete globalThis.__send;
 return (json)=>{
    const {id,error,result}=JSON.parse(json);
    if(timers.has(id)){const fn=timers.get(id);timers.delete(id);fn();return}
    const promise=pending.get(id);
    if(!promise)return;
    pending.delete(id);
    if(error!==undefined)promise.reject(Error(error));
    else promise.resolve(result);
 };
})`;

async function main() {
  const engine = await newQuickJSWASMModuleFromVariant(variant.default);
  const runtime = engine.newRuntime();
  runtime.setMemoryLimit(48 * 1024 * 1024);
  runtime.setMaxStackSize(512 * 1024);
  let deadline = Date.now() + 3000;
  runtime.setInterruptHandler(() => Date.now() > deadline);
  const vm = runtime.newContext();
  let count = 0;
  let sent = 0;
  const send = vm.newFunction("send", (arg) => {
    if (!arg || vm.typeof(arg) !== "string")
      throw Error("invalid cell message");
    const raw = vm.getString(arg);
    sent += raw.length;
    if (++count > 2048 || sent > 24 * 1024 * 1024)
      throw Error("cell output limit exceeded");
    port.postMessage(JSON.parse(raw));
  });
  vm.setProp(vm.global, "__send", send);
  send.dispose();
  const source =
    prelude +
    "(__send," +
    JSON.stringify(workerData.catalog) +
    "," +
    JSON.stringify(workerData.store) +
    ")";
  const deliver = vm.unwrapResult(vm.evalCode(source, "prelude.js"));
  vm.unwrapResult(
    vm.evalCode(CODEX_CELL_HELPERS, "codex-helpers.js"),
  ).dispose();
  const result = vm.unwrapResult(
    vm.evalCode(workerData.code, "cell.mjs", { type: "module" }),
  );
  function drain() {
    // A permanently unsettled promise can be resumed by a timer, tool reply
    // or cancellation. Bound microtask chains as well as synchronous code.
    for (;;) {
      const executed = runtime.executePendingJobs(64);
      if (executed.error) throw Error(errorText(vm.dump(executed.error)));
      if (Date.now() > deadline) throw Error("cell CPU time exceeded");
      const settled = vm.getPromiseState(result);
      if (settled.type === "fulfilled") {
        settled.value.dispose();
        port.postMessage({ method: "complete" });
        return;
      }
      if (settled.type === "rejected") {
        const reason = vm.dump(settled.error);
        settled.error.dispose();
        throw Error(String(reason?.message ?? reason));
      }
      if (!executed.value) return;
    }
  }
  port.on("message", (data) => {
    try {
      deadline = Date.now() + 3000;
      const str = vm.newString(JSON.stringify(data));
      try {
        vm.unwrapResult(vm.callFunction(deliver, vm.undefined, str)).dispose();
      } finally {
        str.dispose();
      }
      drain();
    } catch (e) {
      port.postMessage({ method: "failed", error: errorText(e) });
    }
  });
  drain();
}
void main().catch((e) =>
  port.postMessage({ method: "failed", error: errorText(e) }),
);
