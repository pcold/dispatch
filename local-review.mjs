// local-review.mjs <action> <workflow> <changes> <tree> <base sha> <head sha>
// Reviews <tree> as CI does: the prompt, options, risk rules and verdict are the code of pcold/actions in <action>, and
// the inputs come from the project's <workflow>. Prints the result as JSON. local-review.sh starts it in the worktree.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const [action, workflow, changes, tree, base, head] = process.argv.slice(2);
const load = (file) => import(pathToFileURL(`${action}/claude-review/src/${file}`).href);
const { composeSummary, nitsBlockFrom, prepareFindings, reviewOptions, reviewPrompt } = await load('review.ts');
const { highRiskReasons, riskRulesFrom } = await load('risk.ts');
const { required, withInputs } = await load('signIn.ts');

/** The YAML mapping below the line that matches `start`, as the lines of each value. Node cannot read YAML itself. */
function mapping(lines, start) {
  const from = lines.findIndex((line) => start.test(line)) + 1;
  assert(from > 0 && lines[from], `found no ${start}`);
  const indent = lines[from].search(/\S/);
  const values = {};
  let name;
  for (const line of lines.slice(from)) {
    const depth = line.search(/\S/);
    if (depth !== -1 && depth < indent) break;
    if (depth !== indent) values[name]?.push(line);
    else if (line[depth] !== '#') {
      const [, key, value] = /^ *([\w-]+): *(.*)$/.exec(line) ?? assert.fail(`cannot read: ${line}`);
      values[(name = key)] = [value];
    }
  }
  return values;
}

function scalar([first, ...rest]) {
  if (/^\|-?$/.test(first)) {
    const indent = rest.find((line) => line.trim())?.search(/\S/) ?? 0;
    return rest.map((line) => line.slice(indent)).join('\n').trimEnd();
  }
  // Fails on every other form, such as an expression, because a guess could review with other inputs than CI.
  const plainOrQuoted = /^(?:(['"])([^'"\\]*)\1|((?!.*\$\{\{)[^'"|>&*{[#][^#]*?)?)(?: +#.*)?$/;
  const [, , quoted, plain] = plainOrQuoted.exec(first) ?? assert.fail(`cannot read: ${first}`);
  return quoted ?? plain ?? '';
}

const linesOf = (file) => readFileSync(file, 'utf8').split('\n');
const inputs = mapping(linesOf(`${action}/claude-review/action.yml`), /^inputs:$/);
const defaults = Object.entries(inputs).map(([name, value]) => {
  const inline = /^\{.*?\bdefault: ('[^']*'|[^,}]*)/.exec(value[0]);
  const lines = inline ? [inline[1].trim()] : value[0] ? undefined : mapping(value, /^$/).default;
  return [name, lines ? scalar(lines) : ''];
});
const lines = linesOf(workflow);
const uses = lines.findIndex((line) => /^ *uses: *pcold\/actions\/\.github\/workflows\/claude-review\.yml@/.test(line));
const given = Object.entries(mapping(lines.slice(uses), /^ *with:$/)).map(([name, value]) => [name, scalar(value)]);
const environment = {
  ...withInputs({ INPUTS: JSON.stringify(Object.fromEntries([...defaults, ...given])) }),
  BASE_SHA: base,
  HEAD_SHA: head,
  CHANGES_FILE: changes,
};
required(environment, 'HIGH_RISK_PATHS');
const risky = highRiskReasons(riskRulesFrom(environment), base, head, process.cwd()).length > 0;
const model = required(environment, risky ? 'HIGH_RISK_MODEL' : 'STANDARD_MODEL');
const options = reviewOptions(environment, model);

const flags = {
  model,
  'max-turns': options.maxTurns,
  effort: options.effort,
  tools: options.tools,
  allowedTools: options.allowedTools,
  disallowedTools: options.disallowedTools,
  'permission-mode': options.permissionMode,
  'setting-sources': options.settingSources,
  'json-schema': JSON.stringify(options.outputFormat.schema),
  'output-format': 'json',
  'no-session-persistence': null,
  'strict-mcp-config': null,
  ...options.extraArgs,
};
const args = Object.entries(flags).flatMap(([name, value]) => [`--${name}`, ...(value === null ? [] : [String(value)])]);
const { stdout, error } = spawnSync('claude', ['-p', ...args], {
  cwd: tree,
  input: reviewPrompt(environment),
  encoding: 'utf8',
  stdio: ['pipe', 'pipe', 'inherit'],
  maxBuffer: Infinity,
  timeout: Number(required(environment, 'TIMEOUT_MINUTES')) * 60_000,
  killSignal: 'SIGKILL',
});
if (error) throw error;
const result = JSON.parse(stdout);
assert(result.subtype === 'success' && result.structured_output, `the review returned no findings: ${result.result}`);
const findings = prepareFindings(result.structured_output.findings);
const summary = composeSummary({ findings, notes: '' }, head, nitsBlockFrom(environment));
const [, verdict] = /Verdict: ([A-Z ]+?) at /.exec(summary);
const defects = findings.filter(({ severity }) => severity === 'DEFECT').length;
console.log(JSON.stringify({ verdict, defects, model, findings }));
