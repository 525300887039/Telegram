'use strict';
// Shared presentation functions: demo state stays in prototype.js / interactions.js.
function ConversationRow({name,preview,time,count=0,letter,action,kind='round'}) {
 return `<button class="row" data-action="${action}">${avatar(letter,kind)}<div class="row-copy"><div class="row-title"><strong>${esc(name)}</strong><time>${esc(time)}</time></div><div class="preview"><p>${esc(preview)}</p>${count?`<span class="badge">${count}</span>`:''}</div></div></button>`;
}
function ReplyPreview(reply,{removable=false,missing=false}={}) {
 if(!reply)return '';
 const content=`<div class="quote" data-component="ReplyPreview"><b>回复 ${esc(reply.name||'林晓')}</b><span>${missing?'原消息不可用':esc(reply.text)}</span></div>`;
 return removable?`<div class="reply-strip">${content}${act('cancel-reply','取消回复','close')}</div>`:content;
}
function AttachmentTile(file,removable=false) {
 return `<div class="attachment-tile">${file.url?`<img src="${esc(file.url)}" alt="${esc(file.name)}">`:`<span class="file-symbol">${icon('book')}</span>`}<div><strong>${esc(file.name)}</strong><small>${file.size<1048576?Math.max(1,Math.round(file.size/1024))+' KB':(file.size/1048576).toFixed(1)+' MB'} · ${file.url?'图片':'文件'}</small></div>${removable?`<button type="button" class="icon-btn" data-action="remove-attachment" data-id="${file.id}" aria-label="移除 ${esc(file.name)}">${icon('close')}</button>`:''}</div>`;
}
function MessageBubble(message,{interactive=false,selected=false,selecting=false,missingReply=false,illustration=false}={}) {
 const labels={sent:'已发送',read:'已读',failed:'未发送',queued:'等待网络'};
 return `<div class="message-wrap ${message.out?'outgoing':''} ${selected?'is-selected':''}" data-message-id="${message.id}">${selecting?`<input type="checkbox" data-select="${message.id}" aria-label="选择消息：${esc(message.text||'附件')}" ${selected?'checked':''}>`:''}<div class="bubble ${message.out?'out':''}" data-component="MessageBubble" ${interactive?`tabindex="0" aria-label="${esc(message.out?'我':'林晓')}：${esc(message.text||'附件')}；Shift F10 打开操作"`:''}>${ReplyPreview(message.reply,{missing:missingReply})}<span class="message-text">${esc(message.text)}</span>${illustration?`<button class="link-card article-link" data-action="channel">${window.tgIllustration()}<p>Android 开发 · 折叠屏上的双栏阅读 ↗</p></button>`:''}${(message.attachments||[]).map(f=>AttachmentTile(f)).join('')}<small>${message.time||'09:41'}${message.out?' · '+labels[message.status]:''}</small>${message.reaction?'<span class="reaction" aria-label="已点赞">赞 1</span>':''}</div>${interactive&&!selecting?`<button class="icon-btn bubble-menu" data-action="message-menu" data-id="${message.id}" aria-label="消息操作">${icon('more')}</button>`:''}${message.status==='failed'?`<button class="failed" data-action="retry" data-id="${message.id}">${icon('error')}发送失败 · 点击重试</button>`:''}${message.status==='queued'?'<span class="queue-label" role="status">等待连接，恢复网络后自动发送</span>':''}</div>`;
}
function Composer({draft='',reply=null,attachments=[],missingReply=false}={}) {
 return `${ReplyPreview(reply,{removable:true,missing:missingReply})}${attachments.length?`<div class="attachment-tray" aria-label="待发送附件">${attachments.map(f=>AttachmentTile(f,true)).join('')}</div>`:''}<form class="composer" data-component="Composer">${act('attachment','添加附件','add')}<input name="message" aria-label="消息" autocomplete="off" placeholder="写点什么…" value="${esc(draft)}"><button class="icon-btn send" aria-label="发送消息" ${!draft.trim()&&!attachments.length?'disabled':''} type="submit">${icon('send')}</button></form>`;
}
function EmptyState(kind='empty') {
 return `<div class="empty-state">${icon(kind==='read'?'check':'chat')}<h2>${kind==='read'?'未读都处理好了':'从第一句问候开始'}</h2><p>${kind==='read'?'稍作休息，或回到全部会话。':'给联系人发条消息，让交流从这里开始。'}</p><button class="tonal" data-action="${kind==='read'?'show-all':'new'}">${kind==='read'?'查看全部会话':'新建消息'}</button></div>`;
}
