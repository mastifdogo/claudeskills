// Optional: a wallpaper behind the frame, the visitor's choice, remembered in
// this browser. The wallpapers are the ones the admin added on this server
// (from Wallhaven, see references/wallpapers.md); the browser only ever loads
// them from this server. Load it in <head> WITHOUT defer, after theme.js:
//   <script src="/wallpaper.js"></script>
// It sets data-wallpaper on <html> and --wall-image / --win, which app.css
// reads (the windows turn see-through by the chosen amount).
// On Settings, offer it with:
//   - <div class="walls" data-wallpaper-picker></div>: filled with "None" and
//     a tile per wallpaper on the server (GET /api/wallpapers);
//   - <input type="range" name="wall-opacity" min="50" max="100">: how solid
//     the windows are over the wallpaper.
(() => {
	const KEY = 'myapp.wallpaper';
	const OPACITY = 'myapp.wallpaper.opacity';
	const root = document.documentElement;
	const get = (k) => {
		try {
			return localStorage.getItem(k);
		} catch {
			return null;
		}
	};
	const set = (k, v) => {
		try {
			v == null ? localStorage.removeItem(k) : localStorage.setItem(k, v);
		} catch {}
	};
	const valid = (id) => typeof id === 'string' && /^[A-Za-z0-9]{1,16}$/.test(id);
	const opacity = () => {
		const o = Number(get(OPACITY));
		return o >= 50 && o <= 100 ? o : 85;
	};
	const apply = () => {
		const id = get(KEY);
		if (valid(id)) {
			root.dataset.wallpaper = id;
			root.style.setProperty('--wall-image', `url("/api/wallpapers/${id}")`);
		} else {
			delete root.dataset.wallpaper;
			root.style.removeProperty('--wall-image');
		}
		root.style.setProperty('--win', opacity() / 100);
	};
	apply();

	const fill = async () => {
		const boxes = document.querySelectorAll('[data-wallpaper-picker]');
		if (!boxes.length) return;
		let list = [];
		let loaded = false;
		try {
			const res = await fetch('/api/wallpapers');
			if (res.ok) {
				list = (await res.json()).wallpapers || [];
				loaded = true;
			}
		} catch {}
		for (const box of boxes) {
			box.replaceChildren();
			const tile = (id, label) => {
				const b = document.createElement('button');
				b.type = 'button';
				b.className = 'wall';
				b.title = label;
				b.setAttribute('aria-label', label);
				b.setAttribute('aria-pressed', String((get(KEY) || null) === id));
				b.addEventListener('click', () => {
					set(KEY, id);
					apply();
					fill();
				});
				return b;
			};
			const none = tile(null, 'No wallpaper');
			none.textContent = 'None';
			box.append(none);
			for (const w of list.filter((w) => valid(w.id))) {
				const b = tile(w.id, `Wallpaper: ${w.topic_name || w.id}`);
				b.style.backgroundColor = /^#[0-9a-f]{6}$/i.test(w.colors?.[0]) ? w.colors[0] : '';
				b.style.backgroundImage = `url("/api/wallpapers/${w.id}/thumb")`;
				box.append(b);
			}
			if (!list.length) {
				const p = document.createElement('p');
				p.className = 'small muted';
				p.textContent = 'No wallpapers on this server yet: an admin adds them on the Wallpapers page.';
				box.append(p);
			}
		}
		// A wallpaper the admin removed: back to none.
		if (loaded && valid(get(KEY)) && !list.some((w) => w.id === get(KEY))) {
			set(KEY, null);
			apply();
		}
	};
	const wire = () => {
		for (const r of document.querySelectorAll('input[type="range"][name="wall-opacity"]')) {
			r.value = String(opacity());
			r.addEventListener('input', () => {
				set(OPACITY, r.value);
				apply();
			});
		}
		fill();
	};
	if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', wire);
	else wire();
	addEventListener('storage', (e) => {
		if (e.key === KEY || e.key === OPACITY) apply();
	});
})();
