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
 const stringify=v=>typeof v==="string"?v:JSON.stringify(v)??String(v);
 const text=(value)=>emit({method:"text",text:stringify(value)});
 const image=value=>{
    const url=typeof value==="string"?value:value.image_url??("data:"+value.mimeType+";base64,"+value.data);
    if(!/^data:image\/(jpeg|png|gif|webp);base64,[a-zA-Z0-9+/]+=*$/.test(url))throw Error("expected a base64 image");
    emit({method:"image",url});
 };
 Object.assign(globalThis,{
   ALL_TOOLS:catalog,tools,text,image,
   content:value=>{if(value?.type==="image")image(value);else if(value?.type==="text")text(value.text);else text(value)},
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
