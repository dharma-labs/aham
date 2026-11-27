const state = {
  view: "home",
  library: [],
  theme: "dark",
  homeNext: null,
  searchNext: null,
  searchQuery: "",
  loading: false,
};

const $ = (id) => document.getElementById(id);

function setTheme(theme) {
  state.theme = theme;
  document.documentElement.dataset.theme = theme;
  $("theme-toggle").textContent = theme === "dark" ? "LIGHT" : "DARK";
  $("theme-row").textContent = theme === "dark"
    ? "Black background, white text"
    : "White background, black text";
}

function show(view) {
  state.view = view;
  document.querySelectorAll(".view").forEach((el) => el.classList.remove("active"));
  document.querySelectorAll(".nav-item").forEach((el) =>
    el.classList.toggle("active", el.dataset.nav === view));
  $("view-" + view).classList.add("active");
  if (view === "library") renderLibrary();
}

function youtubeId(url) {
  try {
    const u = new URL(url);
    if (u.hostname.includes("youtu.be")) return u.pathname.slice(1);
    return u.searchParams.get("v") || "";
  } catch { return ""; }
}

function card(video) {
  const el = document.createElement("article");
  el.className = "card";
  const thumb = video.thumbnail
    ? `<img src="${video.thumbnail}" alt="" loading="lazy" />` : "";
  el.innerHTML = `
    <div class="thumb">${thumb}${video.duration ? `<span class="badge">${video.duration}</span>` : ""}</div>
    <h3>${video.title}</h3>
    <p>${video.channel}</p>`;
  el.onclick = () => play(video);
  return el;
}

function append(items, target) {
  items.forEach((video) => target.appendChild(card(video)));
}

async function fetchPage(kind, queryString) {
  const res = await fetch(`/api/${kind}?${queryString}`);
  if (!res.ok) throw new Error("HTTP " + res.status);
  return res.json();
}

async function loadHome(more) {
  if (state.loading) return;
  state.loading = true;
  try {
    const qs = more && state.homeNext ? "next=" + encodeURIComponent(state.homeNext) : "";
    const page = await fetchPage("home", qs);
    append(page.items, $("home-grid"));
    state.homeNext = page.next;
  } catch (error) {
    if (!more) {
      $("home-grid").innerHTML =
        '<p class="hint">Could not load the feed: ' + error.message + "</p>";
    }
  } finally {
    state.loading = false;
  }
}

async function runSearch(q, more) {
  if (q) state.searchQuery = q;
  if (!state.searchQuery.trim()) return;
  if (state.loading) return;
  state.loading = true;
  try {
    let qs = "q=" + encodeURIComponent(state.searchQuery);
    if (more && state.searchNext) qs += "&next=" + encodeURIComponent(state.searchNext);
    if (!more) { $("search-grid").innerHTML = ""; state.searchNext = null; }
    const page = await fetchPage("search", qs);
    append(page.items, $("search-grid"));
    state.searchNext = page.next;
    if (!more && page.items.length === 0) {
      $("search-grid").innerHTML = '<p class="hint">No results.</p>';
    }
  } catch (error) {
    $("search-grid").innerHTML =
      '<p class="hint">Search failed: ' + error.message + "</p>";
  } finally {
    state.loading = false;
  }
}

function play(video) {
  const id = youtubeId(video.url);
  if (!id) { window.open(video.url, "_blank"); return; }
  $("player-title").textContent = video.title;
  $("player-frame").src =
    "https://www.youtube.com/embed/" + id + "?autoplay=1&rel=0&modestbranding=1";
  $("player").classList.remove("hidden");
  if (!state.library.some((v) => v.url === video.url)) state.library.unshift(video);
}

function closePlayer() {
  $("player").classList.add("hidden");
  $("player-frame").src = "";
}

function renderLibrary() {
  const list = $("library-list");
  list.innerHTML = "";
  state.library.forEach((video) => {
    const li = document.createElement("li");
    li.innerHTML = `<strong>${video.title}</strong><span>${video.channel}</span>`;
    li.onclick = () => play(video);
    list.appendChild(li);
  });
  $("library-empty").style.display = state.library.length ? "none" : "block";
}

async function loadServices() {
  const res = await fetch("/api/services");
  const services = await res.json();
  const ul = $("services");
  ul.innerHTML = "";
  services.forEach((service, index) => {
    const li = document.createElement("li");
    li.innerHTML = `<strong>${service.name}</strong>${index === 0 ? "<span>CURRENT</span>" : ""}`;
    ul.appendChild(li);
  });
}

/* endless catalogue: load the next page when the user reaches the bottom */
window.addEventListener("scroll", () => {
  const nearBottom =
    window.innerHeight + window.scrollY >= document.body.offsetHeight - 700;
  if (!nearBottom) return;
  if (state.view === "home" && state.homeNext) loadHome(true);
  if (state.view === "explore" && state.searchNext) runSearch(null, true);
});

document.addEventListener("click", (event) => {
  const nav = event.target.closest("[data-nav]");
  if (nav) { event.preventDefault(); show(nav.dataset.nav); }
});

$("theme-toggle").onclick = () => setTheme(state.theme === "dark" ? "light" : "dark");
$("theme-row").onclick = () => setTheme(state.theme === "dark" ? "light" : "dark");
$("player-back").onclick = closePlayer;
$("search-input").addEventListener("keydown", (e) => {
  if (e.key === "Enter") runSearch(e.target.value, false);
});

setTheme("dark");
show("home");
loadHome(false);
loadServices().catch(() => {});
