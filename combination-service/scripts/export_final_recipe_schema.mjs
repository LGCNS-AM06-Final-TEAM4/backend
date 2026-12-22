/** Export final compact recipe input without changing runtime data. Node >=20. */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {publishOutput} from './publish_output.mjs';
import {compact, ingredientLookup} from './ingredient_dictionary.mjs';
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'..');
const dataRoot=process.env.COMBINATION_DATA_ROOT || path.join(root,'data/curated');
const dictionaryPath=process.env.INGREDIENT_SYNONYMS_PATH || path.join(dataRoot,'ingredient_synonyms.json');
const input=process.argv[2];
if(!input)throw Error('Usage: node scripts/export_final_recipe_schema.mjs <input.jsonl> [output-directory]');
const out=process.argv[3] ? path.resolve(process.argv[3]) : path.join(root,'data/integrated/recipes_final');
const bytes=fs.readFileSync(input);
const rows=bytes.toString('utf8').replace(/^\uFEFF/,'').split(/\r?\n/).filter(x=>x.trim()).map(JSON.parse);
assert(rows.length > 0, 'empty recipe input is not allowed');
const dictionary=JSON.parse(fs.readFileSync(dictionaryPath,'utf8'));
const lookup=ingredientLookup(dictionary);
const policy=JSON.parse(fs.readFileSync(path.join(dataRoot,'recipe_review_policy.json'),'utf8'));
assert(policy.excluded_recipe_ids && typeof policy.excluded_recipe_ids === 'object' && !Array.isArray(policy.excluded_recipe_ids), 'excluded_recipe_ids must be an object');
const recipes=[],ingredients=[],ids=new Set(),concepts=new Map();let repeat=0, excludedCount=0;
for(const r of rows){
  assert(r && typeof r === 'object' && !Array.isArray(r), 'recipe must be an object');
  assert(typeof r.recipe_id === 'string' && r.recipe_id.trim().length > 0, 'recipe_id must be a non-empty string');
  assert(r.recipe_id === r.recipe_id.trim(), 'recipe_id must not have surrounding whitespace');
  assert(!ids.has(r.recipe_id), `duplicate recipe_id: ${r.recipe_id}`);ids.add(r.recipe_id);
  assert(typeof r.base_servings === 'number' && Number.isFinite(r.base_servings) && r.base_servings > 0, 'base_servings must be a finite positive number');
  assert(Array.isArray(r.ingredients) && r.ingredients.length > 0, 'ingredients must be a non-empty array');
  for(const i of r.ingredients){
    assert(i && typeof i === 'object' && !Array.isArray(i), 'ingredient must be an object');
    assert(typeof i.key === 'string' && i.key.trim(), 'ingredient key must be a non-empty string');
    assert(i.quantity === null || (typeof i.quantity === 'number' && Number.isFinite(i.quantity) && i.quantity > 0), 'ingredient quantity must be null or a finite positive number');
    assert(i.unit == null || (typeof i.unit === 'string' && i.unit.trim()), 'ingredient unit must be null or a non-empty string');
    assert(i.name == null || (typeof i.name === 'string' && i.name.trim()), 'ingredient name must be null or a non-empty string');
  }
  // Apply reviewed exclusions before creating recipe/concept links. Input rows
  // are still validated, and the original input file is never changed.
  if(Object.hasOwn(policy.excluded_recipe_ids,r.recipe_id)){excludedCount++;continue;}
  recipes.push({recipe_id:r.recipe_id,name:r.name,source_kind:r.source_kind,category:r.category,family:r.family,
    cooking_method:r.cooking_method,image_url:r.image_url,base_servings:r.base_servings,
    servings_basis:r.servings_basis,servings_evidence:r.servings_evidence,
    title:r.search?.title??null,hash_tag:r.search?.hash_tag??null,situation:r.search?.situation??null,
    popularity_score:r.search?.popularity_score??null,ingredient_text:r.search?.ingredient_text??null,
    omitted_optional:r.omitted_optional??null});
  const seen=new Set();
  r.ingredients.forEach((i,line_index)=>{
    assert(typeof i.key==='string');assert(i.quantity===null||typeof i.quantity==='number');
    if(seen.has(i.key))repeat++;seen.add(i.key);
    const entry=lookup.get(compact(i.key));if(entry)concepts.set(entry.semantic_id,entry);
    ingredients.push({recipe_id:r.recipe_id,line_index,ingredient_key:i.key,ingredient_name:i.name??i.key,
      semantic_id:entry?.semantic_id??null,quantity:i.quantity,unit:i.unit,status:i.status??null,
      prep:i.prep??null,component_servings:i.component_servings??null,product_link_order:i.product_link_order??null});
  });
}
// Verify all input fields are represented; fail on future unexpected fields.
const top=new Set(['recipe_id','name','source_kind','category','family','cooking_method','image_url','base_servings','servings_basis','servings_evidence','ingredients','search','omitted_optional']);
const ik=new Set(['key','name','quantity','unit','status','prep','component_servings','product_link_order']);
const sk=new Set(['title','hash_tag','situation','popularity_score','ingredient_text']);
for(const r of rows){for(const k of Object.keys(r))assert(top.has(k),k);for(const k of Object.keys(r.search??{}))assert(sk.has(k),k);for(const i of r.ingredients)for(const k of Object.keys(i))assert(ik.has(k),k);}
for(const i of ingredients){assert(ids.has(i.recipe_id));assert(i.semantic_id===null||concepts.has(i.semantic_id));}
assert.equal(new Set(ingredients.map(i=>JSON.stringify([i.recipe_id,i.line_index]))).size,ingredients.length);
assert(recipes.length > 0, 'no recipes remain after reviewed exclusions; existing output is preserved');
const manifest={input_sha256:crypto.createHash('sha256').update(bytes).digest('hex'),recipes:recipes.length,
  input_recipe_rows:rows.length,excluded_recipe_rows:excludedCount,review_policy_version:policy.version,
  ingredient_rows:ingredients.length,repeated_keys_within_recipe:repeat,
  mapped_from_existing_synonym_dictionary:ingredients.filter(i=>i.semantic_id!==null).length,
  unmapped_ingredient_rows:ingredients.filter(i=>i.semantic_id===null).length,
  semantic_mapping_policy:'EXISTING_DICTIONARY_ONLY; no invented concept approvals',
  quantity_policy:'Source quantity/unit retained; assumed recipe-total, not converted to grams or verified servings',
  checks:{unique_recipe_ids:true,unique_recipe_lines:true,known_source_fields:true,concept_references:true}};
// Validate the complete input before creating any output files.
const jsonl=data=>data.map(x=>JSON.stringify(x)).join('\n')+(data.length?'\n':'');
publishOutput(out, {
  'recipe.jsonl': jsonl(recipes),
  'recipe_ingredient.jsonl': jsonl(ingredients),
  'referenced_ingredient_concepts.jsonl': jsonl([...concepts.values()]),
  'manifest.json': JSON.stringify(manifest,null,2)+'\n',
});
console.log(JSON.stringify(manifest,null,2));
