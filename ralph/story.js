#!/usr/bin/env node
// Story bookkeeping for the ralph loop, so iterations never cat the whole
// prd.json or hand-write node one-liners to flip `passes`.
//
//   node ralph/story.js next          next story to work on (lowest priority number, passes=false)
//   node ralph/story.js show <ID>     title, description, acceptance criteria, notes
//   node ralph/story.js pass <ID>     set passes=true
//   node ralph/story.js note <ID>     append stdin to the story's notes
//   node ralph/story.js list          one line per story: priority id passes title
//
// RALPH_PRD overrides the prd.json path (used by ralph/story.test.mjs).
// Tests: node --test ralph/story.test.mjs
'use strict';

const fs = require('fs');
const path = require('path');

const PRD = process.env.RALPH_PRD || path.join(__dirname, 'prd.json');

function load() { return JSON.parse(fs.readFileSync(PRD, 'utf8')); }
function save(prd) { fs.writeFileSync(PRD, JSON.stringify(prd, null, 2) + '\n'); }
function fail(msg) { process.stderr.write(`story.js: ${msg}\n`); process.exit(1); }
function find(prd, id) {
  const story = prd.userStories.find((s) => s.id === id);
  if (!story) fail(`no story "${id}" in ${PRD}`);
  return story;
}

const [cmd, id] = process.argv.slice(2);
const prd = load();

switch (cmd) {
  case 'next': {
    const open = prd.userStories.filter((s) => !s.passes).sort((a, b) => a.priority - b.priority);
    if (open.length === 0) { console.log('ALL STORIES PASS - reply with <promise>COMPLETE</promise>'); break; }
    const s = open[0];
    console.log(`${s.id} ${s.title}  (priority ${s.priority}; ${open.length} open)`);
    break;
  }
  case 'show': {
    if (!id) fail('usage: show <ID>');
    const s = find(prd, id);
    console.log(`${s.id} - ${s.title}  (priority ${s.priority}, passes: ${s.passes})\n`);
    console.log(`${s.description}\n\nAcceptance criteria:`);
    s.acceptanceCriteria.forEach((c, i) => console.log(`  ${i + 1}. ${c}`));
    if (s.notes) console.log(`\nNotes:\n${s.notes}`);
    break;
  }
  case 'pass': {
    if (!id) fail('usage: pass <ID>');
    find(prd, id).passes = true;
    save(prd);
    console.log(`${id}: passes=true`);
    break;
  }
  case 'note': {
    if (!id) fail('usage: note <ID>  (note text on stdin)');
    const s = find(prd, id);
    const text = fs.readFileSync(0, 'utf8').trim();
    if (!text) fail('empty note on stdin');
    s.notes = s.notes ? `${s.notes}\n${text}` : text;
    save(prd);
    console.log(`${id}: note appended`);
    break;
  }
  case 'list':
    [...prd.userStories].sort((a, b) => a.priority - b.priority)
      .forEach((s) => console.log(`${String(s.priority).padStart(3)} ${s.id} ${s.passes ? 'PASS' : '----'} ${s.title}`));
    break;
  default:
    fail('usage: node ralph/story.js next | show <ID> | pass <ID> | note <ID> | list');
}
