import {describe,it,expect} from "vitest";
import {WatchElicitationAdapter} from "../src/watch-elicitation.js";
import {exactMcpToolConfirmation,mcpToolConfirmationContract} from "../src/watch-mcp-tool-approval.js";
const request={serverName:"cua-driver",mode:"form",threadId:"chat",turnId:"turn",
  message:'Allow the cua-driver MCP server to run tool "inspect"?',
  requestedSchema:{type:"object",properties:{}},
  _meta:{codex_approval_kind:"mcp_tool_call",persist:["session","always"],tool_description:"Inspect the selected app",tool_params:{app:"Chrome"},tool_params_display:[]}};
function record(patch={}){return new WatchElicitationAdapter().observe(1,1,{...request,...patch},0)!;}
describe("observed cua-driver empty MCP confirmation",()=>{
 it("shows full request parameters and one-request scope",()=>{
  expect(exactMcpToolConfirmation(record())).toContain('"app": "Chrome"');
  expect(exactMcpToolConfirmation(record())).toContain('No session or permanent grant');
 });
 it.each(["accept","decline"] as const)("allows exact %s without persistent grants",action=>{
  const r=record();expect(mcpToolConfirmationContract(r,{action,content:action==="accept"?{}:null})).toBe(true);
  expect(mcpToolConfirmationContract(r,{action,content:{persist:"always"}})).toBe(false);
 });
 it("rejects other providers, form fields, unknown authority metadata and truncated details",()=>{
  for(const patch of [{serverName:"codex_apps"},{mode:"openai/form"},{turnId:null},
   {requestedSchema:{type:"object",properties:{approved:{type:"boolean"}}}},
   {requestedSchema:{type:"object",properties:{},required:["missing"]}},
   {_meta:{...request._meta,codex_approval_kind:"browser_auth"}},
   {_meta:{...request._meta,challenge:"proof"}},
   {_meta:{...request._meta,persist:"global"}},
   {_meta:{...request._meta,tool_params:{text:"x".repeat(4000)}}}])
    expect(exactMcpToolConfirmation(record(patch))).toBeNull();
 });
});
