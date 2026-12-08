import {Spider, htmlQuery} from 'catvod';

/**
 * 4kvms.net —— FongMi-TV QuickJS 爬虫
 *
 * 站点性质：自研 Go 后端，无 CMS 公开接口，播放地址由页面内的 wasm 动态生成，
 * 因此这里不尝试解析直链，而是把「集」映射到 /play/{playId}?episode={n}，
 * 由 playerContent 返回 webview:// 交给 WebView 播放通道。
 *
 * 站点唯一可匿名调用的 JSON 接口：
 *   GET /api/search?q={kw}&page={pg}&page_size={n}
 * 返回里的 id 是数字（如 1365），而播放页用 9 位 playId（如 cgzobx1c9），
 * 两者无接口映射，只能从站内搜索页 HTML 里抓 href="/play/xxxx"。
 */

const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';

const DEFAULTS = {
    host: 'https://www.4kvms.net',
    albums: 'https://4kvm.staticimgjs.org',
    pageSize: 30,
    // 分类表：key 是站点路由 slug（决定抓哪个列表页），value 是显示名
    classes: '{"movie":"电影","tv":"剧集","anime":"动漫","show":"综艺"}',
};

const CATEGORY_PAGE = {
    movie: '/movie',
    tv: '/tv',
    anime: '/anime',
    show: '/show',
};

const PLAY_ID = /\/play\/([0-9a-z]{6,12})(?![\w/-])/gi;
const MAX_PAGES_PER_CATEGORY = 6;
const MAX_PAGES_PER_QUERY = 6;
const FULL_WIDTH = /[\uff01\uff08\uff09\uff1a\uff1b\uff0c\uff1f\uff5e\uff02]/g;

export default class FourKvms extends Spider {

    init(extend) {
        let custom = {};
        if (typeof extend === 'string' && extend.trim()) {
            try {
                custom = JSON.parse(extend);
            } catch (error) {
                throw new Error(`4kvms ext 必须是 JSON：${error?.message || error}`);
            }
        }
        this.config = Object.assign({}, DEFAULTS, custom && typeof custom === 'object' ? custom : {});
        this.host = String(this.config.host || DEFAULTS.host).trim().replace(/\/+$/, '');
        this.albums = String(this.config.albums || DEFAULTS.albums).trim().replace(/\/+$/, '');
        this.pageSize = Math.max(1, Math.min(50, Number(this.config.pageSize) || DEFAULTS.pageSize));
        this.classes = this.parseClasses(this.config.classes);
        this.cache = new Map();
    }

    parseClasses(value) {
        if (value && typeof value === 'object' && !Array.isArray(value)) return value;
        try {
            const parsed = JSON.parse(typeof value === 'string' && value.trim() ? value : DEFAULTS.classes);
            if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return parsed;
        } catch (error) {
            this.log(`4kvms classes 解析失败：${error?.message || error}`);
        }
        return JSON.parse(DEFAULTS.classes);
    }

    /* ------------------------------------------------------------------ 首页 */

    async homeContent(filter) {
        return {class: Object.entries(this.classes).map(([id, name]) => ({type_id: id, type_name: name || id}))};
    }

    async homeVideoContent() {
        return {list: await this.listCategory('movie', '1')};
    }

    /* ------------------------------------------------------------------ 分类 */

    async categoryContent(tid, pg, filter, extend) {
        const page = Math.max(1, Number(pg) || 1);
        const items = await this.listCategory(tid, page, extend);
        return {
            page,
            pagecount: items.length < this.pageSize ? page : page + 1,
            limit: this.pageSize,
            total: page * this.pageSize,
            list: items,
        };
    }

    async listCategory(tid, page, extend) {
        const path = CATEGORY_PAGE[tid];
        if (!path) return [];
        if (page > MAX_PAGES_PER_CATEGORY) return [];
        const query = this.buildCategoryQuery(extend);
        const html = await this.getHtml(`${this.host}${path}?page=${page}${query ? `&${query}` : ''}`);
        return this.parseList(html);
    }

    buildCategoryQuery(extend) {
        if (!extend || typeof extend !== 'object') return '';
        return Object.entries(extend)
            .map(([key, value]) => [key, value === null || value === undefined ? '' : String(value)])
            .filter(([key, value]) => key && value && key !== 'tid' && key !== 'pg')
            .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(value)}`)
            .join('&');
    }

    /* ------------------------------------------------------------------ 搜索 */

    async searchContent(key, quick, pg) {
        const page = Math.max(1, Number(pg) || 1);
        if (page > MAX_PAGES_PER_QUERY) return {page, pagecount: page, total: 0, list: []};
        const keyword = String(key || '').trim();
        if (!keyword) return {page: 1, pagecount: 1, total: 0, list: []};

        const body = await this.getText(`${this.host}/api/search?q=${encodeURIComponent(keyword)}&page=${page}&page_size=${this.pageSize}`);
        let data;
        try {
            data = JSON.parse(body);
        } catch (error) {
            throw new Error(`4kvms 搜索返回不是 JSON：${body.slice(0, 120)}`);
        }
        if (Number(data?.code) !== 200) throw new Error(`4kvms 搜索失败：${data?.message || data?.code}`);

        const rows = Array.isArray(data?.data?.list) ? data.data.list : [];
        const items = [];
        for (const row of rows) {
            const item = this.toVod(row);
            if (item) items.push(item);
        }
        await this.attachPlayIds(items, keyword, quick === true);

        const pageCount = items.length < this.pageSize ? page : page + 1;
        return {page, pagecount: Math.max(1, pageCount), limit: this.pageSize, total: Math.max(items.length, page * this.pageSize), list: items};
    }

    toVod(row) {
        if (!row || typeof row !== 'object') return null;
        const title = String(row.title || '').trim();
        if (!title) return null;
        const id = String(row.id === undefined || row.id === null ? '' : row.id).trim();
        if (!id) return null;
        return {
            vod_id: id,
            vod_name: title,
            vod_pic: this.picture(row.poster || row.cover),
            vod_remarks: this.remarks(row),
            vod_year: row.year ? String(row.year) : '',
            vod_content: this.clean(row.description),
            vod_tag: '',
        };
    }

    remarks(row) {
        const total = Number(row.vod_total) || 0;
        const updated = Number(row.updated_episodes) || 0;
        if (total > 0 && updated > 0) return `${updated}/${total}`;
        if (updated > 0) return `更新至${updated}`;
        if (Number(row.isvip) === 1) return 'VIP';
        return '';
    }

    /**
     * 把数字 id 换成 playId。搜索接口不给 playId，只能回落到站内搜索页 HTML。
     * 匹配失败时保留原有的 vod_tag，detailContent 会再用 vod_name 补抓一次。
     */
    async attachPlayIds(items, keyword, quick) {
        if (!items.length) return;
        const missing = items.filter(item => !this.playIdOf(item.vod_id));
        if (!missing.length) return;
        let mapping;
        try {
            mapping = await this.searchPlayIds(keyword);
        } catch (error) {
            this.log(`4kvms 抓取 playId 失败：${error?.message || error}`);
            return;
        }
        this.mergePlayIds(missing, mapping);
        if (quick) return;
        const rest = missing.filter(item => !this.playIdOf(item.vod_id));
        if (!rest.length) return;
        await this.mapItems(rest, async item => {
            if (this.playIdOf(item.vod_id)) return;
            try {
                this.mergePlayIds([item], await this.searchPlayIds(item.vod_name));
            } catch (error) {
                this.log(`4kvms 单条补抓 playId 失败：${item.vod_name} ${error?.message || error}`);
            }
        }, 3);
    }

    mergePlayIds(items, mapping) {
        if (!mapping || !mapping.size) return;
        const used = new Set();
        for (const item of items) {
            const keys = this.titleKeys(item.vod_name);
            let hit = null;
            for (const key of keys) {
                if (!mapping.has(key)) continue;
                const candidates = mapping.get(key).filter(id => !used.has(id));
                if (candidates.length) {
                    hit = candidates[0];
                    break;
                }
            }
            if (!hit) continue;
            used.add(hit);
            item.vod_id = hit;
            item.vod_tag = '';
        }
    }

    async searchPlayIds(keyword) {
        const text = String(keyword || '').trim();
        if (!text) return new Map();
        const html = await this.getHtml(`${this.host}/search?q=${encodeURIComponent(text)}`);
        return this.playIdsFromHtml(html);
    }

    /**
     * 站内搜索页 / 分类页的卡片结构未做反向解析，直接按「文本 → 最近的 /play/ 链接」建立映射：
     * 取每个卡片锚点的 title 或文本作为键，值是其 href 中的 playId。
     */
    playIdsFromHtml(html) {
        const mapping = new Map();
        if (!html) return mapping;
        const doc = this.htmlQuery(html, {
            queries: {
                cards: {
                    selector: 'a[href*="/play/"]',
                    maxRows: 400,
                    fields: {
                        href: {attribute: 'href'},
                        title: {attribute: 'title'},
                        alt: {selector: 'img', attribute: 'alt'},
                        heading: {selector: 'h3, h2, .name, .title, [class*=name], [class*=title]'},
                        text: {},
                    },
                },
                headings: {
                    selector: 'h3, .vod-name, .item-title, [class*=title]',
                    maxRows: 400,
                    fields: {text: {}},
                },
            },
        });
        const add = (name, id) => {
            for (const key of this.titleKeys(name)) {
                if (!mapping.has(key)) mapping.set(key, []);
                const list = mapping.get(key);
                if (!list.includes(id)) list.push(id);
            }
        };
        for (const card of doc?.cards || []) {
            const id = this.playIdOf(card.href);
            if (!id) continue;
            const name = this.pickName(card.title, card.alt, card.heading, card.text);
            if (name) add(name, id);
        }
        for (const heading of doc?.headings || []) {
            const text = heading?.text;
            const ids = [];
            for (const match of String(text || '').matchAll(PLAY_ID)) ids.push(match[1]);
            if (ids.length === 1) add(text, ids[0]);
        }
        return mapping;
    }

    /* ------------------------------------------------------------------ 详情 */

    async detailContent(ids) {
        const raw = Array.isArray(ids) ? ids[0] : ids;
        if (!raw) return {list: []};
        const request = this.parsePlayRequest(String(raw));

        let playId = request.playId && !/^\d+$/.test(request.playId) ? request.playId : '';
        let title = request.title;
        if (!playId) {
            const located = await this.locate(request.playId, title);
            playId = located.playId;
            title = title || located.title;
        }
        if (!playId) return {list: []};

        const html = await this.getHtml(`${this.host}/play/${playId}`);
        const meta = this.parseDetail(html);
        const name = meta.name || title || `4kvms-${playId}`;
        const count = Math.max(1, meta.count);
        const episodes = [];
        // 集号用 @ 连接：vod_play_url 以 # 分集，若这里也用 #，客户端会把集号切成独立地址
        for (let i = 1; i <= count; i++) episodes.push(`${meta.single ? '正片' : `第${i}集`}$${playId}@${i}`);
        // 直链：站点未提供 JSON 详情接口，只有一集时直接给播放页，点击后由 WebView 接管

        const vod = {
            vod_id: playId,
            vod_name: name,
            vod_pic: meta.poster ? this.picture(meta.poster) : '',
            vod_year: meta.year,
            vod_area: meta.area,
            vod_actor: meta.actors,
            vod_director: meta.director,
            vod_content: meta.content,
            vod_remarks: request.remarks,
            vod_play_from: '4K影视',
            vod_play_url: episodes.join('#'),
        };
        return {list: [vod]};
    }

    /** 卡片名称优先级：title > img alt > 标题子元素 > 整块文本，太短（如「1」「第2集」）的丢掉 */
    pickName(...candidates) {
        let fallback = '';
        for (const value of candidates) {
            const text = this.clean(value);
            if (!text) continue;
            if (this.isNoise(text)) continue;
            if (!fallback) fallback = text;
            if (text.length >= 2) return text;
        }
        return fallback;
    }

    isNoise(text) {
        return /^(\d{1,4}|第\s*\d+\s*[集话話期]|更新至\s*\d+|全\s*\d+\s*[集话話]|\d+(\.\d+)?\s*分|HD|BD|TC|TS|4K|2160P|1080P|720P|VIP|预告|正片)$/i.test(text);
    }

    /** 详情请求有两种来源：[playId] 或 [numericId/原名称$$$备注] */
    parsePlayRequest(raw) {
        const parts = raw.split('$$$');
        return {
            playId: (parts[0] || '').trim(),
            title: (parts[2] || '').trim(),
            remarks: (parts[1] || '').trim(),
        };
    }

    async locate(id, title) {
        if (id && !/^\d+$/.test(id)) return {playId: id, title};
        const queries = [];
        if (title) queries.push(title);
        if (id) queries.push(id);
        for (const query of queries) {
            try {
                const mapping = await this.searchPlayIds(query);
                for (const key of this.titleKeys(title || query)) {
                    const hit = mapping.get(key);
                    if (hit && hit.length) return {playId: hit[0], title: title || query};
                }
                if (!title) {
                    for (const list of mapping.values()) if (list.length) return {playId: list[0], title: query};
                }
            } catch (error) {
                this.log(`4kvms locate 失败 ${query}：${error?.message || error}`);
            }
        }
        return {playId: '', title};
    }

    parseDetail(html) {
        const meta = {name: '', poster: '', count: 1, single: false, year: '', area: '', actors: '', director: '', content: ''};
        if (!html) return meta;

        const data = this.htmlQuery(html, {
            queries: {
                head: {
                    selector: 'h1, h2',
                    maxRows: 20,
                    fields: {text: {}},
                },
                poster: {
                    selector: '[data-poster], meta[property="og:image"], .player',
                    maxRows: 4,
                    fields: {poster: {attribute: 'data-poster'}, og: {attribute: 'content'}},
                },
                episodes: {
                    selector: '[data-episode]',
                    maxRows: 1,
                    fields: {episode: {attribute: 'data-episode'}},
                },
                counts: {
                    selector: '[data-count]',
                    maxRows: 4,
                    fields: {count: {attribute: 'data-count'}},
                },
                texts: {
                    selector: '[data-line], .text-gray-400, .text-gray-500',
                    maxRows: 120,
                    fields: {text: {}},
                },
            },
        });

        for (const row of data?.head || []) {
            const text = this.clean(row?.text);
            if (text && !meta.name) meta.name = text;
        }
        for (const row of data?.poster || []) {
            const poster = row?.poster || row?.og;
            if (poster && !meta.poster) meta.poster = poster;
        }
        const counts = [];
        for (const row of data?.counts || []) {
            const value = parseInt(row?.count, 10);
            if (Number.isFinite(value) && value > 0) counts.push(value);
        }
        for (const row of data?.episodes || []) {
            const value = parseInt(row?.episode, 10);
            if (Number.isFinite(value) && value > 0) counts.push(value);
        }
        const lineCount = this.episodeCountFromLine(html);
        if (lineCount > 0) counts.push(lineCount);
        if (counts.length) meta.count = Math.max(...counts);
        meta.single = meta.count <= 1;

        const blocks = [];
        for (const row of data?.texts || []) {
            const text = this.clean(row?.text);
            if (!text) continue;
            const match = text.match(/^(年份|地區|地区|主演|导演|導演|简介|簡介)[:：]\s*(.+)$/);
            if (match) this.assignMeta(meta, match[1], match[2]);
            else if (text.length > 40) blocks.push(text);
        }
        if (!meta.content) meta.content = blocks.slice(0, 3).join('\n');
        return meta;
    }

    episodeCountFromLine(html) {
        const match = String(html || '').match(/episodeCount\s*:\s*(\d+)/);
        return match ? parseInt(match[1], 10) || 0 : 0;
    }

    assignMeta(meta, label, value) {
        const text = this.clean(value);
        if (!text) return;
        if (label === '年份') meta.year = text;
        else if (label === '地区' || label === '地區') meta.area = text;
        else if (label === '主演') meta.actors = text;
        else if (label === '导演' || label === '導演') meta.director = text;
        else if (label === '简介' || label === '簡介') meta.content = text;
    }

    /* ------------------------------------------------------------------ 播放 */

    async playerContent(flag, id, vipFlags) {
        const [playId, episode] = this.splitEpisode(String(id || ''));
        if (!playId) throw new Error('4kvms 播放参数为空');
        const index = Math.max(1, Number(episode) || 1);
        const target = `${this.host}/play/${playId}?episode=${index}`;
        return {
            parse: 0,
            jx: 0,
            url: `webview://${target}`,
            header: {
                'User-Agent': UA,
                Referer: `${this.host}/play/${playId}`,
                'Accept-Language': 'zh-CN,zh;q=0.9',
            },
        };
    }

    /* ------------------------------------------------------------------ 工具 */

    async getText(url) {
        const reply = await this.req(url);
        return String(reply?.content ?? '');
    }

    async getHtml(url) {
        return this.getText(url);
    }

    req(url) {
        return this.net.req(url, {
            headers: {
                'User-Agent': UA,
                Referer: `${this.host}/`,
                'Accept-Language': 'zh-CN,zh;q=0.9',
            },
            timeout: 15000,
        }).then(reply => {
            if (!reply) throw new Error('4kvms 请求无响应');
            if (reply.error) throw new Error(`${url} -> ${reply.error}`);
            const code = Number(reply.code) || 0;
            if (code && (code < 200 || code >= 300)) throw new Error(`${url} -> HTTP ${reply.code}`);
            return reply;
        });
    }

    htmlQuery(html, plan) {
        try {
            const result = htmlQuery(String(html || ''), JSON.stringify(plan));
            return typeof result === 'string' ? JSON.parse(result) : result || {};
        } catch (error) {
            this.log(`4kvms htmlQuery 失败：${error?.message || error}`);
            return {};
        }
    }

    async mapItems(items, mapper, limit) {
        const size = Math.max(1, limit || 3);
        let index = 0;
        const worker = async () => {
            while (index < items.length) {
                const current = items[index++];
                await mapper(current);
            }
        };
        await Promise.all(Array.from({length: Math.min(size, items.length) || 1}, worker));
    }

    playIdOf(value) {
        const match = String(value || '').match(/\/play\/([0-9a-z]{6,12})(?![\w/-])/i);
        return match ? match[1] : '';
    }

    splitEpisode(value) {
        const raw = String(value || '').trim();
        const separator = raw.lastIndexOf('@');
        if (separator < 0) return [raw, '1'];
        return [raw.slice(0, separator).trim(), raw.slice(separator + 1).trim()];
    }

    titleKeys(name) {
        const text = this.clean(name);
        if (!text) return [];
        const keys = new Set();
        keys.add(text);
        keys.add(this.simplify(text));
        keys.add(this.normalize(text));
        keys.add(this.normalize(this.simplify(text)));
        const head = text.split(/[\s·:：\-—(（\[【]/)[0].trim();
        if (head && head.length > 1) keys.add(this.normalize(this.simplify(head)));
        return [...keys].filter(Boolean);
    }

    simplify(text) {
        return String(text || '').replace(FULL_WIDTH, ch => ({
            '\uff01': '!', '\uff08': '(', '\uff09': ')', '\uff1a': ':', '\uff1b': ';',
            '\uff0c': ',', '\uff1f': '?', '\uff5e': '~', '\uff02': '"',
        }[ch] || ch));
    }

    normalize(text) {
        return String(text || '')
            .replace(/[\s\u3000]+/g, '')
            .replace(/[·・:：\-—_()（）\[\]【】<>《》"'’,，.。!！?？~～]/g, '')
            .toLowerCase();
    }

    clean(text) {
        return String(text === null || text === undefined ? '' : text).replace(/\s+/g, ' ').trim();
    }

    picture(url) {
        const value = this.clean(url);
        if (!value) return '';
        if (/^https?:\/\//i.test(value)) return value;
        if (value.startsWith('//')) return `https:${value}`;
        if (value.startsWith('/')) return `${this.albums}${value}`;
        return value;
    }

    parseList(html) {
        if (!html) return [];
        const data = this.htmlQuery(html, {
            queries: {
                cards: {
                    selector: 'a[href*="/play/"]',
                    maxRows: 300,
                    fields: {
                        href: {attribute: 'href'},
                        title: {attribute: 'title'},
                        img: {selector: 'img', attribute: 'src'},
                        img_alt: {selector: 'img', attribute: 'alt'},
                        heading: {selector: 'h3, h2, .name, .title, [class*=name], [class*=title]'},
                        text: {},
                    },
                },
                covers: {
                    selector: 'img[src]',
                    maxRows: 300,
                    fields: {src: {attribute: 'src'}, alt: {attribute: 'alt'}},
                },
            },
        });
        const seen = new Set();
        const items = [];
        const covers = (data?.covers || []).map(row => ({src: row?.src, alt: this.clean(row?.alt)}));
        for (const card of data?.cards || []) {
            const playId = this.playIdOf(card?.href);
            if (!playId || seen.has(playId)) continue;
            seen.add(playId);
            const name = this.pickName(card?.title, card?.img_alt, card?.heading, card?.text) || playId;
            const cover = card?.img || covers.find(item => item.alt && this.normalize(item.alt) === this.normalize(name))?.src;
            items.push({
                vod_id: playId,
                vod_name: name,
                vod_pic: cover ? this.picture(cover) : '',
                vod_remarks: '',
                vod_tag: '',
            });
            if (items.length >= this.pageSize) break;
        }
        return items;
    }

    log(message) {
        try {
            console.log(message);
        } catch (error) {
            // ignore
        }
    }
}
