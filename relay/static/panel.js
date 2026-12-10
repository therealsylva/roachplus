const status = document.querySelector("#status");
const access = document.querySelector("#access");
const panel = document.querySelector("#panel");
const gallery = document.querySelector("#gallery");
const message = document.querySelector("#message");
const more = document.querySelector("#more");
const refresh = document.querySelector("#refresh");
const waiting = document.querySelector("#waiting");
const alerts = document.querySelector("#notifications");

let online = false;
let page = 0;
let request = null;
const folders = new Map();

function folderGrid(name) {
  if (folders.has(name)) return folders.get(name);
  const section = document.createElement("section");
  section.className = "folder";
  const heading = document.createElement("h3");
  heading.textContent = name || "Shared media";
  const grid = document.createElement("div");
  grid.className = "gallery";
  section.append(heading, grid);
  gallery.append(section);
  folders.set(name, grid);
  return grid;
}

function render(item) {
  const card = document.createElement("article");
  const preview = document.createElement("div");
  preview.className = "preview";
  preview.textContent = item.video ? "Video" : "Photo";
  const image = document.createElement("img");
  const id = encodeURIComponent(item.id);
  image.alt = "";
  image.loading = "lazy";
  image.addEventListener("error", () => image.remove());
  image.src = "/api/file/thumb/" + id;
  preview.append(image);
  const details = document.createElement("div");
  details.className = "details";
  const name = document.createElement("span");
  name.className = "filename";
  name.textContent = item.name;
  name.title = item.name;
  const link = document.createElement("a");
  link.href = "/api/file/download/" + id;
  link.download = item.name;
  link.textContent = "Download";
  details.append(name, link);
  card.append(preview, details);
  return card;
}

async function load(reset) {
  if (!online || (request && !reset)) return;
  if (request) request.abort();
  const current = new AbortController();
  request = current;
  const index = reset ? 0 : page;
  refresh.disabled = true;
  more.disabled = true;
  message.textContent = "Loading media…";
  try {
    const response = await fetch("/api/media?page=" + index, { signal: current.signal });
    if (!response.ok) throw new Error("Media unavailable. Try refreshing.");
    const data = await response.json();
    if (request !== current) return;
    if (reset) {
      gallery.replaceChildren();
      folders.clear();
    }
    for (const item of data.items) folderGrid(item.folder).append(render(item));
    more.hidden = !data.more;
    page = index + 1;
    message.textContent = gallery.childElementCount ? "" : "No shared photos or videos found.";
  } catch (error) {
    if (request === current && !current.signal.aborted) message.textContent = error.message;
  } finally {
    if (request === current) {
      request = null;
      refresh.disabled = !online;
      more.disabled = !online;
    }
  }
}

function connection(connected) {
  const wasOnline = online;
  online = connected;
  status.textContent = connected ? "Burner online" : "Burner offline";
  status.classList.toggle("online", connected);
  refresh.disabled = !connected;
  more.disabled = !connected;
  if (connected && !wasOnline) load(true);
  if (!connected) {
    request?.abort();
    request = null;
    message.textContent = "Waiting for the burner to connect.";
  }
}

function notification(event) {
  waiting.hidden = true;
  const item = document.createElement("li");
  const app = document.createElement("strong");
  app.textContent = event.app;
  const date = new Date(event.time);
  const time = document.createElement("time");
  time.textContent = Number.isFinite(date.getTime()) ? date.toLocaleTimeString() : "";
  const title = document.createElement("p");
  title.textContent = event.title;
  const text = document.createElement("p");
  text.textContent = event.text;
  item.append(app, time);
  if (event.title) item.append(title);
  if (event.text) item.append(text);
  alerts.prepend(item);
  if (alerts.childElementCount > 100) alerts.lastElementChild.remove();
}

async function start() {
  const key = decodeURIComponent(location.hash.slice(1));
  if (key) {
    history.replaceState(null, "", location.pathname);
    const response = await fetch("/api/session", {
      method: "POST",
      headers: { Authorization: "Bearer " + key },
    });
    if (!response.ok) throw new Error("Invalid admin key.");
  }
  const response = await fetch("/api/status");
  if (!response.ok) throw new Error("Admin access required.");
  panel.hidden = false;
  const events = new EventSource("/api/events");
  events.onmessage = ({ data }) => {
    const event = JSON.parse(data);
    if (event.type === "status") connection(event.connected);
    if (event.type === "notification") notification(event);
  };
  events.onerror = () => connection(false);
}

refresh.onclick = () => load(true);
more.onclick = () => load(false);
start().catch(() => {
  status.textContent = "Admin access required";
  access.hidden = false;
});
