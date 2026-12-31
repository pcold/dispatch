// local-review.mjs <action> <workflow> <changes> <base sha> <head sha> <earlier DEFECTs>
// Reviews the checkout in the current directory as CI does: the prompt, options, risk rules and verdict are the code of
// pcold/actions in <action>, and the inputs come from the project's <workflow>. Prints the result as JSON.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { accessSync, readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const [action, workflow, changes, base, head, earlier] = process.argv.slice(2);
const load = (file) => import(pathToFileURL(`${action}/claude-review/src/${file}`).href);
const { composeSummary, nitsBlockFrom, prepareFindings, reviewOptions, reviewPrompt } = await load('review.ts');
const { highRiskReasons, riskRulesFrom } = await load('risk.ts');
const { required, withInputs } = await load('signIn.ts');

// Node cannot read YAML. These functions read the forms that the two files use, and fail on every other one, because a
// skipped input could make this another review than that of the CI.

/** The entries of a block mapping, each with the lines of its value. */
function mapping(lines) {
  const indent = lines.find((line) => /^\s*[^\s#]/.test(line))?.search(/\S/) ?? 0;
  const values = {};
  let name;
  for (const line of lines) {
    const depth = line.search(/\S/);
    // The items of a list can be as deep as its key.
    if (depth === -1 || depth > indent || (depth === indent && /^ *-( |$)/.test(line))) values[name]?.push(line);
    else if (line[depth] === '#' || line === '---') continue;
    else if (depth < indent) break;
    else {
      const [, , key, value] = /^ *(['"]?)([\w-]+)\1:(?: +(.*))?$/.exec(line) ?? assert.fail(`cannot read: ${line}`);
      values[(name = key)] = [value?.trimEnd() ?? ''];
    }
  }
  return values;
}

function below([first, ...rest]) {
  assert(/^(#.*)?$/.test(first), `cannot read: ${first}`);
  return mapping(rest);
}

function scalar([first, ...rest]) {
  assert(![first, ...rest].join().includes('${{'), `cannot read an expression: ${first}`);
  if (/^\|-?$/.test(first)) {
    const indent = rest.find((line) => line.trim())?.search(/\S/) ?? 0;
    assert(!rest.some((line) => line.trim() && line.search(/\S/) < indent), 'cannot read a comment after a | block');
    return rest.map((line) => line.slice(indent)).join('\n').trimEnd();
  }
  assert(rest.every((line) => /^\s*(#.*)?$/.test(line)), `cannot read a value of several lines: ${first}`);
  const form = /^(?:"([^"\\]*)"|'((?:[^']|'')*)'|([^'"|>&*!{[#].*?)?)(?:(?:^| +)#.*)?$/;
  const [, double, single, plain] = form.exec(first) ?? assert.fail(`cannot read: ${first}`);
  return double ?? single?.replaceAll("''", "'") ?? plain ?? '';
}

const fileMapping = (file) => mapping(readFileSync(file, 'utf8').split(/\r?\n/));
const inputs = below(fileMapping(`${action}/claude-review/action.yml`).inputs);
const defaults = Object.entries(inputs).map(([name, value]) => {
  const inline = /^\{(?:.*?\bdefault: *('(?:[^']|'')*'|[^,}]*))?.*\}$/.exec(value[0]);
  return [name, scalar(inline ? [inline[1]?.trim() ?? '', ...value.slice(1)] : (below(value).default ?? ['']))];
});
const uses = /^ *uses: *(pcold\/actions|\.)\/\.github\/workflows\/claude-review\.yml(@|\s|$)/;
const job = Object.values(below(fileMapping(workflow).jobs)).find((lines) => lines.some((line) => uses.test(line)));
const given = Object.entries(below(below(job).with)).map(([name, value]) => [name, scalar(value)]);
const environment = {
  ...withInputs({ INPUTS: JSON.stringify(Object.fromEntries([...defaults, ...given])) }),
  BASE_SHA: base,
  HEAD_SHA: head,
  CHANGES_FILE: changes,
};
accessSync(required(environment, 'CONTRACT'));
// In CI, the review can read the threads of the pull request. Here, only this list tells it that a DEFECT is not new.
const reported = readFileSync(earlier, 'utf8');
if (reported) {
  environment.INSTRUCTIONS = `${environment.INSTRUCTIONS ?? ''}
Earlier reviews of this branch reported the DEFECTs below, and the author has tried to fix them. Review the whole diff as
always. For a DEFECT below that still stands or is back, posted is true. For any other finding, posted is false.
${reported}`;
}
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
const args = Object.entries(flags).flatMap(([name, value]) => [
  `--${name}`,
  ...(value === null ? [] : [String(value)]),
]);
// job.sh lets a command of the session run for 30 minutes. A push that is stopped there would leave no message.
const minutes = Math.min(Number(required(environment, 'TIMEOUT_MINUTES')), 28);
const { stdout, error } = spawnSync('claude', ['-p', ...args], {
  input: reviewPrompt(environment),
  encoding: 'utf8',
  stdio: ['pipe', 'pipe', 'inherit'],
  maxBuffer: Infinity,
  timeout: minutes * 60_000,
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
