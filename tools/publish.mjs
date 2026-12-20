import { readFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';

const repo = 's1y4x1/BJTUCA-Android';
const git = (...args) => execFileSync('git', args, {encoding:'utf8'}).trim();
if (git('remote','get-url','origin').replace(/\.git$/, '') !== 'https://github.com/' + repo ||
    git('status','--porcelain')) throw Error('请先提交 Android 仓库的修改，或使用 -NoPublish');
const sha = git('rev-parse','HEAD');
if (git('ls-remote','origin','refs/heads/main').split(/\s/)[0] !== sha)
  throw Error('请先将当前提交推送到 main');
const {version} = JSON.parse(await readFile('version.json','utf8'));
const tag = 'v' + version;
const name = 'BJTUCA-' + tag + '.apk';
const apk = await readFile('.apk/' + name);
const digest = createHash('sha256').update(apk).digest('hex');
const token = process.env.GH_TOKEN || execFileSync('git',['credential','fill'], {
  input:'protocol=https\nhost=github.com\nusername=s1y4x1\n\n', encoding:'utf8'
}).match(/^password=(.+)$/m)?.[1].trim();
if (!token) throw Error('请先登录 GitHub');
async function request(path, method='GET', data, upload=false) {
  const host = upload ? 'uploads.github.com' : 'api.github.com';
  const res = await fetch('https://' + host + '/repos/' + repo + '/releases' + path, {
    method, redirect:'error', headers:{Authorization:'Bearer '+token,
      'Content-Type':upload?'application/vnd.android.package-archive':'application/json'},
    body:upload?data:JSON.stringify(data)
  });
  if (res.status === 404 && method === 'GET') return null;
  if (!res.ok) throw Error(method+' '+path+': HTTP '+res.status);
  return res.json();
}
const previous = await request('/tags/'+tag);
if (previous) {
  if (!previous.assets.some(a=>a.name===name && a.digest==='sha256:'+digest))
    throw Error('此版本已发布，请递增 version.json 中的版本和版本码');
  console.log(previous.html_url);
} else {
  const draft = await request('', 'POST', {tag_name:tag,target_commitish:sha,name:'BJTUCA Android '+tag,
    draft:true,body:'SHA-256: '+digest});
  const asset = await request('/'+draft.id+'/assets?name='+name,'POST',apk,true);
  if (asset.size!==apk.length || asset.digest!=='sha256:'+digest) throw Error('上传校验失败，已保留草稿');
  const release = await request('/'+draft.id,'PATCH',{draft:false,make_latest:'true'});
  console.log(release.html_url);
}
