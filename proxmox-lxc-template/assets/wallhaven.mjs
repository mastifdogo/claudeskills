// Wallpapers from Wallhaven (wallhaven.cc), kept on this server. The admin
// searches Wallhaven from the admin page; the server downloads the chosen
// ones into its data directory, and visitors' browsers only ever get them
// from this server. Taken from mastifdogo/devotion_app (server/src/wallpapers.js).
// See references/wallpapers.md.
//
// Only safe-for-work images (purity 100), and no Wallhaven account or API key.
// Node 18+ (global fetch). Storage is yours: the functions here return what
// to save (bytes, type, sha256, size, colours); keep the rows in the app's
// database and the files under <data dir>/wallpapers/.
import { createHash } from 'node:crypto';

const API = 'https://wallhaven.cc/api/v1';
// Where Wallhaven serves images from. Nothing is downloaded from anywhere else.
const IMAGE_HOSTS = new Set(['w.wallhaven.cc', 'th.wallhaven.cc']);
const IMAGE_TYPES = { 'image/jpeg': 'jpg', 'image/png': 'png', 'image/webp': 'webp' };
const MAX_IMAGE = 30 * 1024 * 1024;
const UA = { 'user-agent': 'myapp-server' }; // APP: your app's name

/** Topic buttons on the admin page: a name and the Wallhaven search words for it. */
export const TOPICS = [
	{ id: 'nature', name: 'Nature', q: 'nature' },
	{ id: 'mountains', name: 'Mountains', q: 'mountains' },
	{ id: 'ocean', name: 'Ocean', q: 'ocean' },
	{ id: 'forest', name: 'Forest', q: 'forest' },
	{ id: 'sky', name: 'Sky', q: 'sky' },
	{ id: 'minimalist', name: 'Minimalist', q: 'minimalism' },
	{ id: 'space', name: 'Space', q: 'space' },
	{ id: 'architecture', name: 'Architecture', q: 'architecture' },
	{ id: 'abstract', name: 'Abstract', q: 'abstract' },
];

/** A Wallhaven id, the only thing a browser may send to add a wallpaper. */
export const isWallhavenId = (id) => /^[A-Za-z0-9]{1,16}$/.test(String(id ?? ''));

export class WallpaperError extends Error {
	constructor(message, status = 502) {
		super(message);
		this.name = 'WallpaperError';
		this.status = status;
	}
}

/**
 * The search URL. Always SFW.
 *   kinds: { general, anime, people } (none = general)   order: top | latest | random
 *   portrait: only images at least 1080x1920 and taller than wide (phones);
 *   false for a desktop page, where landscape ones suit better.
 */
export function searchUrl({ q = '', kinds = { general: true }, order = 'top', portrait = false, page = 1, seed = '' } = {}) {
	const bits = [kinds.general, kinds.anime, kinds.people].map((k) => (k ? '1' : '0')).join('');
	const params = new URLSearchParams({ q: String(q).trim().slice(0, 100), categories: bits === '000' ? '100' : bits, purity: '100' });
	if (order === 'latest') params.set('sorting', 'date_added');
	else if (order === 'random') {
		params.set('sorting', 'random');
		if (isWallhavenId(seed)) params.set('seed', seed); // the same seed keeps "Load more" in the same random order
	} else {
		params.set('sorting', 'toplist');
		params.set('topRange', '1M');
	}
	if (portrait) {
		params.set('ratios', 'portrait');
		params.set('atleast', '1080x1920');
	} else {
		params.set('atleast', '1920x1080');
	}
	params.set('page', String(Math.max(1, Math.min(1000, Number(page) || 1))));
	return `${API}/search?${params}`;
}

/** Wallhaven's search answer as the admin page shows it; anything not SFW is dropped. */
export function parseSearch(json) {
	const list = Array.isArray(json?.data) ? json.data : [];
	const meta = json?.meta || {};
	return {
		results: list
			.filter((w) => w && isWallhavenId(w.id) && w.purity === 'sfw' && imageUrl(w.thumbs?.large))
			.map((w) => ({
				id: w.id,
				thumb: w.thumbs.large, // shown straight from th.wallhaven.cc on the admin page only (see the CSP)
				resolution: w.resolution ?? null,
				colors: Array.isArray(w.colors) ? w.colors.slice(0, 5) : [],
			})),
		page: meta.current_page ?? 1,
		last_page: meta.last_page ?? 1,
		seed: meta.seed ?? null,
	};
}

function imageUrl(raw) {
	try {
		const url = new URL(raw);
		return url.protocol === 'https:' && IMAGE_HOSTS.has(url.hostname) ? url.href : null;
	} catch {
		return null;
	}
}

async function getJson(url, fetchImpl) {
	let res;
	try {
		res = await fetchImpl(url, { headers: UA, signal: AbortSignal.timeout(20000) });
	} catch (err) {
		throw new WallpaperError(`Could not reach Wallhaven: ${err.cause?.code || err.message}`);
	}
	if (res.status === 429) throw new WallpaperError('Wallhaven is busy (too many requests). Try again in a minute.', 429);
	if (res.status === 404) throw new WallpaperError('Wallhaven has no such wallpaper.', 404);
	if (!res.ok) throw new WallpaperError(`Wallhaven answered ${res.status}.`);
	return res.json().catch(() => {
		throw new WallpaperError('Wallhaven sent something that is not JSON.');
	});
}

export async function search(options, fetchImpl = fetch) {
	return parseSearch(await getJson(searchUrl(options), fetchImpl));
}

/** One image from Wallhaven's image hosts, its type and size checked while it streams in. */
async function download(url, fetchImpl) {
	let res;
	try {
		res = await fetchImpl(url, { headers: UA, signal: AbortSignal.timeout(60000) });
	} catch (err) {
		throw new WallpaperError(`Could not download the image: ${err.cause?.code || err.message}`);
	}
	if (!res.ok) throw new WallpaperError(`The image download answered ${res.status}.`);
	if (res.url && !imageUrl(res.url)) throw new WallpaperError('The image download was sent to another site.');
	const type = String(res.headers.get('content-type') || '').split(';')[0].trim().toLowerCase();
	if (!IMAGE_TYPES[type]) throw new WallpaperError(`Not an image (${type || 'no type'}).`);
	if (Number(res.headers.get('content-length')) > MAX_IMAGE) throw new WallpaperError('The image is too large.');
	const chunks = [];
	let size = 0;
	for await (const chunk of res.body ?? []) {
		size += chunk.length;
		if (size > MAX_IMAGE) {
			await res.body.cancel?.()?.catch(() => {});
			throw new WallpaperError('The image is too large.');
		}
		chunks.push(chunk);
	}
	const data = Buffer.concat(chunks);
	if (data.length < 100) throw new WallpaperError('The image is empty.');
	return { data, type, ext: IMAGE_TYPES[type] };
}

/**
 * Looks a wallpaper up by its id and downloads it and its thumbnail. Only an
 * id comes from the browser, never a URL: the server asks Wallhaven itself.
 * Returns what to store; write the files as <id>.<ext> and <id>-thumb.<ext>
 * (to a .part name first, then rename).
 */
export async function fetchWallpaper(id, fetchImpl = fetch) {
	if (!isWallhavenId(id)) throw new WallpaperError('Not a Wallhaven id.', 400);
	const w = (await getJson(`${API}/w/${id}`, fetchImpl))?.data;
	if (!w || w.purity !== 'sfw') throw new WallpaperError('Only safe-for-work wallpapers can be added.', 400);
	const full = imageUrl(w.path);
	const thumbUrl = imageUrl(w.thumbs?.large) || imageUrl(w.thumbs?.small);
	if (!full || !thumbUrl) throw new WallpaperError('Wallhaven gave no image for this wallpaper.');
	const image = await download(full, fetchImpl);
	const thumb = await download(thumbUrl, fetchImpl);
	return {
		id,
		width: Number(w.dimension_x) || null,
		height: Number(w.dimension_y) || null,
		colors: Array.isArray(w.colors) ? w.colors.slice(0, 5) : [],
		image,
		thumb,
		sha256: createHash('sha256').update(image.data).digest('hex'),
		source_url: `https://wallhaven.cc/w/${id}`,
	};
}
