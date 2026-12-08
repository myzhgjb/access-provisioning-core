/* 权限开通工作台 · 前端
 * 纯原生 JS，无构建、无 CDN 依赖，离线可跑。
 */

const FLOW = [
    { key: 'SUBMITTED', label: '已提交' },
    { key: 'MANAGER_APPROVAL', label: '主管审批' },
    { key: 'SECURITY_REVIEW', label: '安全审核' },
    { key: 'PROVISIONING', label: '开通中' },
    { key: 'ACTIVE', label: '已生效' },
    { key: 'EXPIRING', label: '即将到期' },
    { key: 'REVOKED', label: '已回收' }
];

const STATE_META = {
    SUBMITTED: ['gray', '已提交'],
    MANAGER_APPROVAL: ['blue', '主管审批'],
    SECURITY_REVIEW: ['blue', '安全审核'],
    PROVISIONING: ['teal', '开通中'],
    ACTIVE: ['green', '已生效'],
    EXPIRING: ['amber', '即将到期'],
    REVOKED: ['gray', '已回收'],
    REJECTED: ['red', '已拒绝']
};

const STEP_META = {
    WAITING: ['gray', '未开始'],
    PENDING: ['amber', '待签字'],
    APPROVED: ['green', '已通过'],
    REJECTED: ['red', '已驳回']
};

const state = {
    selectedId: null,
    requests: [],
    detail: null,
    dashboard: null,
    templates: []
};

/* ---------------- 基础工具 ---------------- */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) {
        throw new Error((data && data.message) || ('请求失败 ' + res.status));
    }
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3600);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({
        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[c]);
}

function badge(text, color) {
    return `<span class="badge ${color}">${esc(text)}</span>`;
}

function hhmm(iso) {
    if (!iso) return '--:--';
    return iso.replace('T', ' ').slice(11, 16);
}

function dayTime(iso) {
    if (!iso) return '--';
    return iso.replace('T', ' ').slice(5, 16);
}

/* ---------------- 数据加载 ---------------- */

async function reload(keepSelection = true, preferredId = null) {
    const [dashboard, requests, templates] = await Promise.all([
        api('/api/dashboard'),
        api('/api/requests'),
        api('/api/templates')
    ]);
    state.dashboard = dashboard;
    state.requests = requests;
    state.templates = templates;

    if (preferredId && requests.some(i => i.id === preferredId)) {
        state.selectedId = preferredId;
    } else if (!keepSelection || !state.selectedId || !requests.some(i => i.id === state.selectedId)) {
        // 默认聚焦"待审"的申请，其次是最新一条
        const pending = requests.find(i => i.state === 'MANAGER_APPROVAL' || i.state === 'SECURITY_REVIEW');
        state.selectedId = pending ? pending.id : (requests.length ? requests[0].id : null);
    }
    if (state.selectedId) {
        await loadDetail(state.selectedId);
    } else {
        state.detail = null;
    }
    render();
}

async function loadDetail(id) {
    state.detail = await api('/api/requests/' + encodeURIComponent(id));
}

/* ---------------- 渲染 ---------------- */

function render() {
    renderKpis();
    renderMatrix();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('cpBadge').textContent = '检查点 run ' + (d.checkpointRuns || 0);
    document.getElementById('ledgerBadge').textContent = '幂等账本 ' + (d.ledgerDone || 0) + ' 条';
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '待审 / 待开通', value: d.pendingReview || 0, foot: '含两级审批与开通中' },
        { label: '生效中授权', value: d.activeGrants || 0, foot: '当前有效的申请单', cls: 'ok' },
        { label: '即将到期', value: d.expiring || 0, foot: '24 小时内到期', cls: 'warn' },
        { label: '已回收', value: d.revoked || 0, foot: '人工回收 + 到期自动回收' },
        { label: '超模板申请', value: d.extraApproval || 0, foot: '需安全额外审批', cls: 'danger' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi ${i.cls || ''}">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${esc(i.value)}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderMatrix() {
    const box = document.getElementById('matrix');
    if (!state.templates.length) {
        box.innerHTML = '<div class="empty">暂无模板</div>';
        return;
    }
    box.innerHTML = state.templates.map(t => `
        <div class="tpl-card">
            <div class="tpl-head">
                <span class="tpl-name">${esc(t.label)}</span>
                <span class="tpl-max">≤ ${t.maxDurationDays} 天</span>
            </div>
            <div class="tpl-mono" style="font-size:10.5px;color:#94a3b8;margin-top:2px">${esc(t.code)}</div>
            <div class="chips">
                ${(t.actions || []).map(a => `<span class="chip${a === 'delete' ? ' hot' : ''}">${esc(a)}</span>`).join('')}
            </div>
        </div>`).join('');
}

function renderList() {
    const box = document.getElementById('requestList');
    if (!state.requests.length) {
        box.innerHTML = '<div class="empty">还没有申请单，点右上角「申请一次越权权限」开始</div>';
        return;
    }
    box.innerHTML = state.requests.map(i => {
        const meta = STATE_META[i.state] || ['gray', i.state];
        const active = i.id === state.selectedId ? ' active' : '';
        return `
        <div class="request-item st-${esc(i.state)}${active}" data-id="${esc(i.id)}">
            <div class="row1">
                <span class="name">${esc(i.requester)} · ${esc(i.resource)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(i.templateLabel)}</span>
                <span>${i.effectiveDurationDays} 天</span>
                ${i.needsExtraApproval ? badge('超模板', 'red') : ''}
            </div>
        </div>`;
    }).join('');

    box.querySelectorAll('.request-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            await loadDetail(state.selectedId);
            render();
        });
    });
}

function renderFlow(r) {
    const idx = FLOW.findIndex(f => f.key === r.state);
    return `<div class="flow">` + FLOW.map((f, i) => {
        let cls = 'flow-step';
        if (r.state === 'REJECTED') {
            if (i === 0) cls += ' done';
            if (i === 1) cls += ' rejected';
        } else {
            if (idx >= 0 && i < idx) cls += ' done';
            if (i === idx) cls += ' current';
        }
        return `<div class="${cls}">
            <div class="dot">${i + 1}</div>
            <div class="lbl">${esc(f.label)}</div>
            <div class="flow-line"></div>
        </div>`;
    }).join('') + `</div>`;
}

function renderPermissions(r) {
    const items = r.permissionItems || [];
    if (!items.length) return '<div class="empty">没有申请任何动作</div>';
    return `<table class="perm-table">
        <thead><tr>
            <th>动作</th><th>说明</th><th>是否在模板内</th><th>授权状态</th>
        </tr></thead>
        <tbody>` + items.map(it => `<tr>
            <td class="mono">${esc(it.action)}</td>
            <td>${esc(it.actionLabel)}</td>
            <td>${it.inTemplate ? badge('模板内', 'green') : badge('超出模板', 'red')}</td>
            <td>${it.granted ? badge('已授权', 'green') : badge('未授权', 'gray')}</td>
        </tr>`).join('') + `</tbody></table>`;
}

function renderSod(r) {
    const parts = [];
    if ((r.sodViolations || []).length) {
        parts.push(`<div class="alert red"><b>职责分离告警：</b>${r.sodViolations.map(esc).join('；')}
            <div style="margin-top:4px;font-size:11.5px">申请人与审批人必须是不同的人，否则等于自批自的权限。</div></div>`);
    } else {
        parts.push('<div class="alert green"><b>职责分离校验通过：</b>申请人不是审批人，审批链路有效</div>');
    }
    if (r.needsExtraApproval) {
        parts.push(`<div class="alert amber"><b>超出模板的动作：</b>${r.extraActions.map(esc).join('、')}
            —— 已标记为需要安全额外审批</div>`);
    }
    return parts.join('');
}

function renderChain(r) {
    if (!r.approvalSteps || !r.approvalSteps.length) {
        return '<div class="empty">尚未生成审批链路（提交后生成 部门主管 → 安全审核）</div>';
    }
    return `<div class="chain">` + r.approvalSteps.map((s, i) => {
        const meta = STEP_META[s.status] || ['gray', s.status];
        return `<div class="chain-step ${s.status.toLowerCase()}">
            <div class="chain-idx">${i + 1}</div>
            <div>
                <div class="chain-role">${esc(s.role)}</div>
                <div class="chain-meta">
                    ${s.operator ? '签字人 ' + esc(s.operator) + ' · ' + hhmm(s.decidedAt) : '等待上一级签字'}
                    ${s.comment ? ' · ' + esc(s.comment) : ''}
                </div>
            </div>
            <div>${badge(meta[1], meta[0])}</div>
        </div>`;
    }).join('') + `</div>`;
}

function renderApprovals(approvals) {
    const pending = (approvals || []).filter(a => a.decision === 'PENDING');
    if (!pending.length) return '<div class="empty">当前没有待审批记录</div>';
    return pending.map(a => `
        <div class="approval-card">
            <div class="ac-title">✍️ 待 ${esc(a.requiredRole)} 签字 ${badge('PENDING', 'amber')}
                ${a.escalated ? badge('已超时', 'red') : ''}</div>
            <div class="ac-sum">${esc(a.summary)}<br/>
                <span style="font-size:11px;color:#94a3b8">审批号 ${esc(a.approvalId)} · 申请人不能自批</span>
            </div>
            <div class="ac-actions">
                <input class="ac-comment" data-id="${esc(a.approvalId)}" placeholder="审批意见（可选）" />
                <button class="btn green btn-approve" data-id="${esc(a.approvalId)}">通过</button>
                <button class="btn red-ghost btn-reject" data-id="${esc(a.approvalId)}">驳回</button>
            </div>
        </div>`).join('');
}

function renderCountdown(r) {
    if (r.state === 'REVOKED') {
        return `<div class="countdown-card dead">
            <div>
                <div style="font-size:11.5px;color:#64748b">授权已回收</div>
                <div class="countdown-num">已回收<small>${esc(r.revokeReason || '')}</small></div>
            </div>
            <div style="text-align:right;font-size:11.5px;color:#64748b">回收时间<br/>${dayTime(r.revokedAt)}</div>
        </div>`;
    }
    if (r.expiresAt === null || r.expiresAt === undefined) {
        return `<div class="countdown-card">
            <div>
                <div style="font-size:11.5px;color:#64748b">尚未开通</div>
                <div class="countdown-num">--<small>开通后开始计时</small></div>
            </div>
            <div style="text-align:right;font-size:11.5px;color:#64748b">计划期限<br/>${r.effectiveDurationDays} 天</div>
        </div>`;
    }
    const hours = r.hoursToExpiry || 0;
    const warn = hours <= 24 ? ' warn' : '';
    return `<div class="countdown-card${warn}">
        <div>
            <div style="font-size:11.5px;color:#64748b">剩余有效期</div>
            <div class="countdown-num">${hours}<small>小时</small></div>
        </div>
        <div style="text-align:right;font-size:11.5px;color:#64748b">
            到期时间<br/><b style="color:#0f172a">${dayTime(r.expiresAt)}</b>
        </div>
    </div>`;
}

function renderGrants(r) {
    if (!r.grants || !r.grants.length) {
        return '<div class="empty">尚未产生授权（审批通过后点「开通权限」）</div>';
    }
    return `<table class="perm-table">
        <thead><tr>
            <th>授权号</th><th>资源</th><th>动作</th><th>到期时间</th><th>状态</th>
        </tr></thead>
        <tbody>` + r.grants.map(g => `<tr>
            <td class="mono">${esc(g.grantId)}</td>
            <td>${esc(g.resource)}</td>
            <td>${esc(g.actionLabel)} <span class="mono">(${esc(g.action)})</span></td>
            <td>${dayTime(g.expiresAt)}</td>
            <td>${g.revoked ? badge('已回收', 'gray') : badge('生效中', 'green')}</td>
        </tr>`).join('') + `</tbody></table>`;
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    return `<div class="timeline">` + cps.map((c, idx) => `
        <div class="tl-item ${idx === cps.length - 1 ? 'hi' : ''}">
            <div class="tl-top">
                <span class="tl-step">#${c.seq} ${esc(c.step)}</span>
                ${badge(c.state, 'gray')}
                <span class="tl-time">${hhmm(c.createdAt)}</span>
            </div>
        </div>`).join('') + `</div>`;
}

function renderAudit(events) {
    if (!events || !events.length) return '<div class="empty">暂无审计记录</div>';
    return `<div class="timeline">` + events.slice().reverse().map(e => `
        <div class="tl-item">
            <div class="tl-top">
                <span class="tl-step">${esc(e.action)}</span>
                <span class="tl-time">${esc(e.actor)} · ${hhmm(e.at)}</span>
            </div>
            <div class="tl-detail">${esc(e.detail || '')}${e.durationMs ? ' · ' + e.durationMs + 'ms' : ''}</div>
        </div>`).join('') + `</div>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail || !state.detail.request) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧申请单查看权限清单与审批链路</p></div>`;
        return;
    }
    const r = state.detail.request;
    const cps = state.detail.checkpoints || [];
    const approvals = state.detail.approvals || [];
    const st = STATE_META[r.state] || ['gray', r.state];
    const events = (state.dashboard && state.dashboard.events) || [];

    const canSubmit = r.state === 'SUBMITTED';
    const canProvision = r.state === 'PROVISIONING';
    const canRevoke = r.state === 'ACTIVE' || r.state === 'EXPIRING';

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(r.requester)} 申请 ${esc(r.resource)}</h3>
                <div class="sub">
                    <span>${esc(r.id)}</span>
                    <span>模板 ${esc(r.templateLabel)}</span>
                    <span>期限 ${r.durationDays} 天 → 生效 ${r.effectiveDurationDays} 天</span>
                    <span>提交于 ${dayTime(r.createdAt)}</span>
                </div>
            </div>
            <div class="detail-actions">
                ${badge(st[1], st[0])}
                ${r.needsExtraApproval ? badge('超模板', 'red') : ''}
                ${canSubmit ? '<button class="btn blue" id="btnSubmit">提交审批</button>' : ''}
                ${canProvision ? '<button class="btn green" id="btnProvision">开通权限</button>' : ''}
                ${canRevoke ? '<button class="btn red" id="btnRevoke">回收权限</button>' : ''}
                <button class="btn" id="btnCrash">模拟崩溃</button>
                <button class="btn" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">开通流程</div>
            ${renderFlow(r)}
        </div>

        <div class="section">
            <div class="section-title">到期倒计时</div>
            ${renderCountdown(r)}
        </div>

        <div class="section">
            <div class="section-title">申请信息</div>
            <div class="grid-2">
                <div class="info-box">
                    <div class="k">申请理由</div>
                    <div class="v">${esc(r.justification || '未填写')}</div>
                </div>
                <div class="info-box">
                    <div class="k">模板允许的动作</div>
                    <div class="v">${(r.allowedActions || []).map(a => `<span class="chip">${esc(a)}</span>`).join(' ')}</div>
                </div>
            </div>
        </div>

        <div class="section">
            <div class="section-title">权限清单（最小权限校验）</div>
            ${renderPermissions(r)}
        </div>

        <div class="section">
            <div class="section-title">合规校验</div>
            ${renderSod(r)}
        </div>

        <div class="section">
            <div class="section-title">审批链路（${r.approvedCount}/2）</div>
            ${renderChain(r)}
        </div>

        <div class="section">
            <div class="section-title">待办审批</div>
            ${renderApprovals(approvals)}
        </div>

        <div class="section">
            <div class="section-title">已授权列表（${(r.grants || []).length}）</div>
            ${renderGrants(r)}
        </div>

        <div class="grid-2" style="margin-top:22px">
            <div>
                <div class="section-title">检查点（${cps.length} 条）</div>
                ${renderCheckpoints(cps)}
            </div>
            <div>
                <div class="section-title">审计日志</div>
                ${renderAudit(events.filter(e => e.requestId === r.id))}
            </div>
        </div>
    `;

    bindDetailActions(r);
}

function bindDetailActions(r) {
    const on = (id, fn) => {
        const el = document.getElementById(id);
        if (el) el.addEventListener('click', fn);
    };

    on('btnSubmit', async () => {
        try {
            await api(`/api/requests/${encodeURIComponent(r.id)}/submit`, { method: 'POST' });
            await reload();
            toast('已提交部门主管审批');
        } catch (e) { toast(e.message, true); }
    });

    on('btnProvision', async () => {
        try {
            const res = await api(`/api/requests/${encodeURIComponent(r.id)}/provision`, { method: 'POST' });
            await reload();
            toast(res.provisioned ? `已开通 ${res.created} 条授权` : res.message, !res.provisioned);
        } catch (e) { toast(e.message, true); }
    });

    on('btnRevoke', async () => {
        try {
            const res = await api(`/api/requests/${encodeURIComponent(r.id)}/revoke`, {
                method: 'POST',
                body: JSON.stringify({ operator: '安全负责人', reason: '人工回收' })
            });
            await reload();
            toast(res.revoked ? '授权已回收' : res.message, !res.revoked);
        } catch (e) { toast(e.message, true); }
    });

    on('btnCrash', async () => {
        try {
            const res = await api(`/api/requests/${encodeURIComponent(r.id)}/crash`, { method: 'POST' });
            await reload();
            toast(res.crashed ? `已模拟强杀：第 ${res.checkpointSeq} 条检查点已落盘，内存上下文已丢弃` : '未触发崩溃');
        } catch (e) { toast(e.message, true); }
    });

    on('btnResume', async () => {
        try {
            await api(`/api/requests/${encodeURIComponent(r.id)}/resume`, { method: 'POST' });
            await reload();
            toast('已从检查点恢复上下文');
        } catch (e) { toast(e.message, true); }
    });

    document.querySelectorAll('.btn-approve').forEach(el => {
        el.addEventListener('click', async () => {
            const box = document.querySelector(`.ac-comment[data-id="${el.dataset.id}"]`);
            try {
                const res = await api(`/api/approvals/${el.dataset.id}/approve`, {
                    method: 'POST',
                    body: JSON.stringify({ operator: '安全负责人', comment: (box && box.value) || '同意开通' })
                });
                await reload();
                toast(res.nextRole ? `已转 ${res.nextRole}` : '审批完成，可以开通权限');
            } catch (e) { toast(e.message, true); }
        });
    });

    document.querySelectorAll('.btn-reject').forEach(el => {
        el.addEventListener('click', async () => {
            const box = document.querySelector(`.ac-comment[data-id="${el.dataset.id}"]`);
            try {
                await api(`/api/approvals/${el.dataset.id}/reject`, {
                    method: 'POST',
                    body: JSON.stringify({ operator: '安全负责人', comment: (box && box.value) || '权限过大，请收窄' })
                });
                await reload();
                toast('已驳回，申请进入已拒绝');
            } catch (e) { toast(e.message, true); }
        });
    });
}

/* ---------------- 顶栏动作 ---------------- */

async function createRequest(opts) {
    const res = await api('/api/requests', { method: 'POST', body: JSON.stringify(opts) });
    state.selectedId = res.request.id;
    return res.request;
}

document.getElementById('btnNew').addEventListener('click', async () => {
    try {
        await createRequest({
            requester: '陈晨', resource: 'prod-mysql-01', templateCode: 'TPL_READONLY',
            actions: ['read'], durationDays: 7, justification: '排查线上慢查询'
        });
        await reload();
        toast('已创建权限申请（只读）');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnDemo').addEventListener('click', async () => {
    const btn = document.getElementById('btnDemo');
    btn.disabled = true;
    btn.textContent = '提交中…';
    try {
        const r = await createRequest({
            requester: '陈晨', resource: 'prod-order-db', templateCode: 'TPL_READONLY',
            actions: ['read', 'write', 'delete'], durationDays: 3,
            justification: '数据修复：需要临时写入与删除权限（超出只读模板）'
        });
        await api(`/api/requests/${encodeURIComponent(r.id)}/submit`, { method: 'POST' });
        await reload();
        toast('已提交：申请里包含 2 项超模板动作，需安全额外审批');
    } catch (e) {
        toast(e.message, true);
    } finally {
        btn.disabled = false;
        btn.textContent = '申请一次越权权限';
    }
});

document.getElementById('btnSweep').addEventListener('click', async () => {
    try {
        const res = await api('/api/sweep', { method: 'POST' });
        await reload();
        toast(`扫描完成：${res.movedToExpiring} 条转为即将到期，${res.revoked} 条自动回收`);
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        await reload();
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

/* ---------------- 启动 ---------------- */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        await reload(true, hashId || null);
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
