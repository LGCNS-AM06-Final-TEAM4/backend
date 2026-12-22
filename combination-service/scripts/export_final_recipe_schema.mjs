/** Export final compact recipe input without changing runtime data. Node >=20. */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'..');
const input=process.argv[2];
if(!input)throw Error('Usage: node scripts/export_final_recipe_schema.mjs <input.jsonl> [output-directory]');
const out=process.argv[3] ? path.resolve(process.argv[3]) : path.join(root,'data/integrated/recipes_final');
const bytes=fs.readFileSync(input);
const rows=bytes.toString('utf8').replace(/^\uFEFF/,'').split(/\r?\n/).filter(x=>x.trim()).map(JSON.parse);
const dictionary=JSON.parse(fs.readFileSync(path.join(root,'data/curated/ingredient_synonyms.json'),'utf8'));
const compact=s=>s.replace(/\s/g,'').toLowerCase();
const lookup=new Map();
for(const e of dictionary.entries)for(const a of [e.canonical_name,...e.aliases]){
  const k=compact(a);assert(!lookup.has(k)||lookup.get(k).semantic_id===e.semantic_id);lookup.set(k,e);
}
const recipes=[],ingredients=[],ids=new Set(),concepts=new Map();let repeat=0;
for(const r of rows){
  assert(r && typeof r === 'object' && !Array.isArray(r), 'recipe must be an object');
  assert(typeof r.recipe_id === 'string' && r.recipe_id.trim().length > 0, 'recipe_id must be a non-empty string');
  assert(!ids.has(r.recipe_id), `duplicate recipe_id: ${r.recipe_id}`);ids.add(r.recipe_id);
  assert(r.base_servings>0);assert(Array.isArray(r.ingredients));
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
const manifest={input_sha256:crypto.createHash('sha256').update(bytes).digest('hex'),recipes:recipes.length,
  ingredient_rows:ingredients.length,repeated_keys_within_recipe:repeat,
  mapped_from_existing_synonym_dictionary:ingredients.filter(i=>i.semantic_id!==null).length,
  unmapped_ingredient_rows:ingredients.filter(i=>i.semantic_id===null).length,
  semantic_mapping_policy:'EXISTING_DICTIONARY_ONLY; no invented concept approvals',
  quantity_policy:'Source quantity/unit retained; assumed recipe-total, not converted to grams or verified servings',
  checks:{unique_recipe_ids:true,unique_recipe_lines:true,known_source_fields:true,concept_references:true}};
// Validate the complete input before creating any output files.
fs.mkdirSync(out,{recursive:true});
const write=(file,data)=>fs.writeFileSync(path.join(out,file),data.map(x=>JSON.stringify(x)).join('\n')+(data.length?'\n':''));
write('recipe.jsonl',recipes);
write('recipe_ingredient.jsonl',ingredients);
write('referenced_ingredient_concepts.jsonl',[...concepts.values()]);
fs.writeFileSync(path.join(out,'manifest.json'),JSON.stringify(manifest,null,2)+'\n');
console.log(JSON.stringify(manifest,null,2));
