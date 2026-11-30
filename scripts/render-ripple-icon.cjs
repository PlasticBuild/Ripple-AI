// Build-authoring exports only. The supplied reference stays byte-for-byte intact;
// the corrected native mark is the source for all current default icon exports.
// Android supplies the themed-icon colors.
const fs=require('node:fs'), path=require('node:path'), crypto=require('node:crypto');
const sharp=require('sharp');
const root=path.resolve(__dirname,'..');
const save=(p,data)=>{fs.mkdirSync(path.dirname(path.join(root,p)),{recursive:true});fs.writeFileSync(path.join(root,p),data);};
const bg='#F5F9FF';
// Native silhouette traced from the owner's standalone mark: two open oval rings,
// a single droplet, and a search-handle tail. No text belongs in a launcher mask.
const paths=[
 'M40.2,10.8 C17,12.7 0,21.4 0,33.1 C0,46.2 23.2,56.3 51.8,56.3 C62.4,56.3 72.8,54.8 81,52.2 C95,47.7 103.2,40.8 103.2,33.1 C103.2,21.6 86.2,12.6 63.6,10.8 L65.8,17.1 C83.1,18.9 92.2,25.1 92.2,32 C92.2,41 74.5,47.3 51.8,47.3 C29.1,47.3 11.2,41 11.2,32 C11.2,25.1 20.6,19 38,17.1 Z',
 'M35.9,21.1 C26.4,23.4 20.4,27.2 20.4,31.9 C20.4,39 34.5,43.1 51.7,43.1 C68.9,43.1 83,38.7 83,31.5 C83,27.1 77.5,23.3 68.4,21.1 C66.6,20.7 65.4,21.3 65.4,22.8 C65.4,24 66.4,24.7 68,25.2 C72.5,26.8 75.1,28.6 75.1,30.7 C75.1,35.2 64.5,38.2 51.7,38.2 C39,38.2 28.6,35.2 28.6,30.7 C28.6,28.6 31.6,26.9 36.2,25.2 C37.7,24.7 38.7,24 38.7,22.8 C38.7,21.3 37.6,20.7 35.9,21.1 Z',
 'M51.9,0 C50.9,0 50.2,0.6 49.5,1.5 C47,5.1 40,14.9 40,20.1 C40,26.8 45.2,31.9 51.8,31.9 C58.4,31.9 63.6,26.8 63.6,20.1 C63.6,14.9 56.8,5.2 54.2,1.5 C53.4,0.5 52.8,0 51.9,0 Z'
];
// The straight round-ended handle follows a radius through the ripple center.
// Draw it behind the outer ring so its join stays smooth at every export size.
const handle={path:'M78,50.4 L99,64.2',width:9,start:{x:78,y:50.4},end:{x:99,y:64.2},center:{x:51.8,y:33.1}};
const svgPaths=color=>`<path d="${handle.path}" fill="none" stroke="${color}" stroke-width="${handle.width}" stroke-linecap="round"/>`+paths.map(d=>`<path d="${d}" fill="${color}"/>`).join('');
const vectorPaths=color=>`<path android:pathData="${handle.path}" android:fillColor="#00000000" android:strokeColor="${color}" android:strokeWidth="${handle.width}" android:strokeLineCap="round"/>`+paths.map(d=>`<path android:pathData="${d}" android:fillColor="${color}"/>`).join('\n');
// Anchor both exports to the outer oval's center, rather than the complete
// mark's bounds (which include the droplet and asymmetric search-handle tail).
// 0.52 keeps the corrected silhouette inside the 66dp adaptive safe circle.
const nativeScale=.52, nativeCenter={x:51.6,y:33.1}, targetCenter={x:54,y:54};
const nativeTranslation={x:+(targetCenter.x-nativeCenter.x*nativeScale).toFixed(4),y:+(targetCenter.y-nativeCenter.y*nativeScale).toFixed(4)};
const monoBody=`<g transform="translate(${nativeTranslation.x} ${nativeTranslation.y}) scale(${nativeScale})">${svgPaths('white')}</g>`;
const colorBody=`<g transform="translate(${nativeTranslation.x} ${nativeTranslation.y}) scale(${nativeScale})">${svgPaths('#0079FF')}</g>`;
const vector=(width,height,viewportWidth,viewportHeight,body)=>`<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="${width}dp" android:height="${height}dp" android:viewportWidth="${viewportWidth}" android:viewportHeight="${viewportHeight}">${body}</vector>\n`;

(async()=>{
 if(process.argv.includes('--check')) {
  const manifest=JSON.parse(fs.readFileSync(path.join(root,'docs/launcher-assets.json'),'utf8'));
  for(const asset of manifest.files) {
   const bytes=fs.readFileSync(path.join(root,asset.path));
   if(bytes.length!==asset.bytes||crypto.createHash('sha256').update(bytes).digest('hex')!==asset.sha256) throw new Error(`Icon asset changed: ${asset.path}`);
  }
  const supplied=await sharp(path.join(root,'docs/icon-source/ripple-mark-reference.png')).metadata();
  if(supplied.width!==1254||supplied.height!==1254||!supplied.hasAlpha) throw new Error('Invalid supplied transparent icon');
  const referenceBytes=fs.readFileSync(path.join(root,'docs/icon-source/ripple-mark-reference.png'));
  if(crypto.createHash('sha256').update(referenceBytes).digest('hex')!==manifest.reference_sha256) throw new Error('Supplied reference bytes changed');
  const foreground=await sharp(path.join(root,'app/src/main/res/drawable-nodpi/ripple_mark_foreground.png')).metadata();
  if(foreground.width!==648||foreground.height!==648||!foreground.hasAlpha) throw new Error('Invalid padded foreground');
  for(const [density,scale] of [['mdpi',1],['hdpi',1.5],['xhdpi',2],['xxhdpi',3],['xxxhdpi',4]]) for(const name of ['ic_launcher','ic_launcher_round','ic_launcher_splash']) {
   const meta=await sharp(path.join(root,`app/src/main/res/mipmap-${density}/${name}.webp`)).metadata();
   const expected=Math.round(48*scale);
   if(meta.width!==expected||meta.height!==expected||!meta.hasAlpha) throw new Error(`Invalid icon dimensions/alpha: ${density}/${name}`);
  }
  for(const api of [26,33])for(const name of ['ic_launcher','ic_launcher_round']) {
   const xml=fs.readFileSync(path.join(root,`app/src/main/res/mipmap-anydpi-v${api}/${name}.xml`),'utf8');
   if(!xml.includes('@drawable/cts_launcher_foreground')||!xml.includes('@drawable/cts_launcher_monochrome')) throw new Error('Adaptive icon reference missing');
  }
  const mono=fs.readFileSync(path.join(root,'app/src/main/res/drawable/cts_launcher_monochrome.xml'),'utf8');
  const value=key=>Number(mono.match(new RegExp(`android:${key}="([^"]+)"`))[1]);
  if(Math.abs(value('translateX')+nativeCenter.x*value('scaleX')-54)>1e-6||
     Math.abs(value('translateY')+nativeCenter.y*value('scaleY')-54)>1e-6) throw new Error('Ripple oval is not centered in the adaptive viewport');
  for(const [file,color] of [['cts_launcher_foreground.xml','#FF0079FF'],['cts_launcher_monochrome.xml','#FFFFFFFF'],['ripple_brand_mark.xml','#FF0079FF']]) {
   const xml=fs.readFileSync(path.join(root,'app/src/main/res/drawable',file),'utf8');
   if(!xml.includes(vectorPaths(color))) throw new Error(`Default mark differs from corrected canonical geometry: ${file}`);
  }
  const cross=(handle.start.x-handle.center.x)*(handle.end.y-handle.center.y)-(handle.start.y-handle.center.y)*(handle.end.x-handle.center.x);
  const centerOffset=Math.abs(cross)/Math.hypot(handle.end.x-handle.start.x,handle.end.y-handle.start.y);
  if(centerOffset>.1) throw new Error('Search handle does not point through the ripple center');
  console.log(JSON.stringify({checked:manifest.files.length,status:'passed',supplied_art:'unchanged transparent reference',handle_center_offset:centerOffset,presets:3}));return;
 }
 const source=fs.readFileSync(path.join(root,'docs/icon-source/ripple-mark-reference.png'));
 const sourceInfo=await sharp(source).metadata();
 if(!sourceInfo.hasAlpha) throw new Error('The supplied mark must already have transparency. Do not strip its background in this export script.');
 if(sourceInfo.width!==1254||sourceInfo.height!==1254) throw new Error('Reference ring anchor requires the unchanged owner-supplied1254px canvas');
 const oldManifestPath=path.join(root,'docs/launcher-assets.json');
 const preserved=fs.existsSync(oldManifestPath)?JSON.parse(fs.readFileSync(oldManifestPath,'utf8')).files.filter(asset=>/cts_(water|splash|classic|rings)|ic_launcher_(splash|classic|rings)/.test(asset.path)):[];
 const fg=await sharp(Buffer.from(`<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="0 0 108 108">${colorBody}</svg>`)).resize(1080,1080).png().toBuffer();
 save('app/src/main/res/drawable-nodpi/ripple_mark_foreground.png',await sharp(fg).resize(648,648).png().toBuffer());
 save('app/src/main/res/drawable/cts_launcher_foreground.xml',vector(108,108,108,108,`<group android:translateX="${nativeTranslation.x}" android:translateY="${nativeTranslation.y}" android:scaleX="${nativeScale}" android:scaleY="${nativeScale}">${vectorPaths('#FF0079FF')}</group>`));
 save('app/src/main/res/drawable/cts_launcher_monochrome.xml',vector(108,108,108,108,`<group android:translateX="${nativeTranslation.x}" android:translateY="${nativeTranslation.y}" android:scaleX="${nativeScale}" android:scaleY="${nativeScale}">${vectorPaths('#FFFFFFFF')}</group>`));
 save('app/src/main/res/drawable/ripple_brand_mark.xml',vector(44,29,104,69,vectorPaths('#FF0079FF')));
 // Backgrounds, adaptive wrappers and prior presets are maintained separately.
 // This export changes only the current default mark and its derived assets.
 const tile=await sharp({create:{width:720,height:720,channels:4,background:bg}}).composite([{input:await sharp(fg).extract({left:180,top:180,width:720,height:720}).png().toBuffer()}]).png().toBuffer();
 for(const [density,scale] of [['mdpi',1],['hdpi',1.5],['xhdpi',2],['xxhdpi',3],['xxxhdpi',4]]){
  for(const name of ['ic_launcher','ic_launcher_round']){
   const n=Math.round(48*scale),r=name.endsWith('round')?n/2:n*.23;
   const mask=Buffer.from(`<svg width="${n}" height="${n}"><rect width="${n}" height="${n}" rx="${r}" fill="white"/></svg>`);
   save(`app/src/main/res/mipmap-${density}/${name}.webp`,await sharp(tile).resize(n,n).composite([{input:mask,blend:'dest-in'}]).webp({lossless:true}).toBuffer());
  }
 }
 const listing=await sharp(tile).resize(512,512).png().toBuffer();
 save('fastlane/metadata/android/en-US/images/icon.png',listing);
 save('docs/launcher-logo.svg',`<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="0 0 108 108">${monoBody}</svg>`);
 const mono=Buffer.from(`<svg width="108" height="108" viewBox="0 0 108 108">${monoBody}</svg>`);
 const preview=await sharp({create:{width:800,height:250,channels:4,background:'#10151e'}}).composite([
  {input:await sharp(listing).resize(180,180).png().toBuffer(),left:20,top:20},
  {input:await sharp(listing).resize(180,180).composite([{input:Buffer.from('<svg width="180" height="180"><circle cx="90" cy="90" r="90" fill="white"/></svg>'),blend:'dest-in'}]).png().toBuffer(),left:220,top:20},
  {input:await sharp(mono).resize(240,240).png().toBuffer(),left:410,top:0},
  {input:Buffer.from('<svg width="800" height="250"><text x="28" y="235" fill="white" font-size="17" font-family="sans-serif">Regular</text><text x="240" y="235" fill="white" font-size="17" font-family="sans-serif">Round</text><text x="450" y="235" fill="white" font-size="17" font-family="sans-serif">Material You mask</text></svg>'),left:0,top:0}
 ]).png().toBuffer();save('docs/ripple-icon-preview.png',preview);
 const files=[];for(const folder of ['app/src/main/res','fastlane/metadata/android/en-US/images']){
  for(const file of fs.readdirSync(path.join(root,folder),{recursive:true})){
   const rel=`${folder}/${file.replaceAll('\\','/')}`;if(!/cts_(water|launcher|splash|classic|rings)|ripple_(mark|brand)|ic_launcher|\/icon\.png$/.test(rel)||!fs.statSync(path.join(root,rel)).isFile())continue;
   const bytes=fs.readFileSync(path.join(root,rel));files.push({path:rel,bytes:bytes.length,sha256:crypto.createHash('sha256').update(bytes).digest('hex')});
  }
 }
 for(const asset of preserved) {
  const current=files.find(file=>file.path===asset.path);
  if(!current||current.sha256!==asset.sha256) throw new Error(`Prior icon preset changed: ${asset.path}`);
 }
 save('docs/launcher-assets.json',JSON.stringify({purpose:'Build128 corrected radial search handle across the native home mark, adaptive icons, raster fallbacks and listing art; preserved prior liquid splash and classic search presets',monochrome:'Shared code-native droplet/two rings/radial search handle for launcher-provided Material You colors',centering:{anchor:'outer ripple ellipse',viewport_dp:108,target_dp:targetCenter,native_source:nativeCenter,native_scale:nativeScale,safe_circle_diameter_dp:66},handle:{...handle,center_tolerance:.1},reference_sha256:crypto.createHash('sha256').update(source).digest('hex'),files},null,2));
 console.log(JSON.stringify({assets:files.length,preview:'docs/ripple-icon-preview.png',supplied_art:'unchanged transparent reference',preserved_preset_assets:preserved.length,presets:3}));
})().catch(e=>{console.error(e);process.exitCode=1});
