const status = document.querySelector("#status");
const access = document.querySelector("#access");
const panel = document.querySelector("#panel");
const gallery = document.querySelector("#gallery");
const message = document.querySelector("#message");
const folderChoice = document.querySelector("#folder");
const limitChoice = document.querySelector("#limit");
const count = document.querySelector("#count");
const findFoldersButton = document.querySelector("#find-folders");
const folderStatus = document.querySelector("#folder-status");
const scrollEnd = document.querySelector("#scroll-end");
const refresh = document.querySelector("#refresh");
const waiting = document.querySelector("#waiting");
const alerts = document.querySelector("#notifications");

let online = false;
let page = 0;
let request = null;
const folderOptions = new Set();
const rendered = new Set();
const notifications = new Map();
const preloadDistance = 480;
let items = [];
let moreAvailable = true;
let failed = false;
let notificationAccess = null;
let checkedItems = 0;
let nativeFolderIndex = false;
let listingReady = false;
let folderIndexComplete = false;
let folderScan = null;
let listFolder = null;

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
  const folder = document.createElement("small");
  folder.className = "folder-path";
  folder.textContent = item.folder || "Shared media";
  folder.title = folder.textContent;
  const link = document.createElement("a");
  link.href = "/api/file/download/" + id;
  link.download = item.name;
  link.textContent = "Download";
  details.append(name, folder, link);
  card.append(preview, details);
  return card;
}

function displayLimit() {
  return limitChoice.value === "all" ? Infinity : Number(limitChoice.value);
}

function folderName() {
  return folderChoice.selectedIndex === 0 ? null : folderChoice.value;
}

function syncGallery(reset = false) {
  if (reset) {
    gallery.replaceChildren();
    rendered.clear();
    checkedItems = 0;
  }
  const selected = folderName();
  const limit = displayLimit();
  while (checkedItems < items.length && rendered.size < limit) {
    const item = items[checkedItems++];
    if ((selected === null || selected === item.folder) && !rendered.has(item.id)) {
      gallery.append(render(item));
      rendered.add(item.id);
    }
  }
  count.textContent = rendered.size === 1 ? "1 item shown" : `${rendered.size} items shown`;
}

function includeFolders(paths) {
  for (const folder of paths) {
    if (folderOptions.has(folder)) continue;
    folderOptions.add(folder);
    folderChoice.add(new Option(folder || "Shared media", folder));
  }
}

function sortFolders() {
  const selection = folderName();
  const paths = [...folderOptions].sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
  folderChoice.length = 1;
  folderOptions.clear();
  includeFolders(paths);
  if (selection !== null) folderChoice.selectedIndex = paths.indexOf(selection) + 1;
}

function updateFolderControls() {
  findFoldersButton.hidden = !online || !listingReady || folderIndexComplete || (nativeFolderIndex && folderScan !== null);
  findFoldersButton.disabled = folderScan !== null;
}

async function findFolders() {
  if (!online || folderIndexComplete || folderScan) return;
  const current = new AbortController();
  folderScan = current;
  const signal = current.signal;
  folderStatus.textContent = "Finding folders…";
  updateFolderControls();
  try {
    if (nativeFolderIndex) {
      const response = await fetch("/api/media/folders", { signal });
      if (!response.ok) throw new Error();
      const data = await response.json();
      if (!signal.aborted) includeFolders(data.folders);
    } else {
      let next = page;
      let more = moreAvailable;
      while (more && !signal.aborted) {
        const response = await fetch("/api/media?page=" + next++, { signal });
        if (!response.ok) throw new Error();
        const data = await response.json();
        if (!signal.aborted) includeFolders(data.items.map(item => item.folder));
        more = data.more;
      }
    }
    if (!signal.aborted) {
      sortFolders();
      folderIndexComplete = true;
      folderStatus.textContent = "";
    }
  } catch {
    if (!signal.aborted) folderStatus.textContent = "Couldn’t list folders. Try again.";
  } finally {
    if (folderScan === current) {
      folderScan = null;
      updateFolderControls();
    }
  }
}

function maybeLoad() {
  if (!online || request || failed) return;
  if (nativeFolderIndex && listFolder !== folderName()) {
    load(true);
    return;
  }
  const rect = scrollEnd.getBoundingClientRect();
  if (moreAvailable && rendered.size < displayLimit()
      && rect.top <= window.innerHeight + preloadDistance && rect.bottom >= 0) {
    load(false);
  }
}

async function load(reset) {
  if (!online || (request && !reset)) return;
  request?.abort();
  const current = new AbortController();
  request = current;
  const params = new URLSearchParams({ page: reset ? 0 : page });
  const selected = nativeFolderIndex ? folderName() : null;
  if (selected !== null) params.set("folder", selected);
  refresh.disabled = true;
  message.textContent = reset ? "Loading media…" : "Loading more media…";
  try {
    const response = await fetch("/api/media?" + params, { signal: current.signal });
    if (!response.ok) throw new Error("Media unavailable. Try refreshing.");
    const data = await response.json();
    if (request !== current) return;
    if (reset) {
      items = [];
      listFolder = selected;
    }
    items.push(...data.items);
    includeFolders(data.items.map(item => item.folder));
    nativeFolderIndex = data.folderIndex === true;
    listingReady = true;
    if (reset && nativeFolderIndex) findFolders();
    if (!nativeFolderIndex && !data.more) {
      sortFolders();
      folderIndexComplete = true;
    }
    updateFolderControls();
    page = Number(params.get("page")) + 1;
    moreAvailable = data.more;
    failed = false;
    syncGallery(reset);
    message.textContent = rendered.size || moreAvailable ? "" : "No shared photos or videos found.";
  } catch (error) {
    if (request === current && !current.signal.aborted) {
      failed = true;
      message.textContent = error.message;
    }
  } finally {
    if (request === current) {
      request = null;
      refresh.disabled = !online;
      requestAnimationFrame(maybeLoad);
    }
  }
}

function connection(connected) {
  const wasOnline = online;
  online = connected;
  status.textContent = connected ? "Burner online" : "Burner offline";
  status.classList.toggle("online", connected);
  refresh.disabled = !connected;
  notificationMessage();
  if (connected && !wasOnline) load(true);
  if (!connected) {
    request?.abort();
    request = null;
    folderScan?.abort();
    folderScan = null;
    folderIndexComplete = false;
    nativeFolderIndex = false;
    listingReady = false;
    folderStatus.textContent = "";
    message.textContent = "Waiting for the burner to connect.";
    replaceNotifications([], null);
  }
  updateFolderControls();
}

function notificationMessage() {
  waiting.hidden = notifications.size > 0;
  waiting.textContent = !online ? "Waiting for the burner to connect."
    : notificationAccess === false ? "Android hasn’t connected Notification Access."
    : notificationAccess === true ? "No active notifications."
    : "Waiting for a new notification on the burner.";
}

function replaceNotifications(items, access) {
  alerts.replaceChildren();
  notifications.clear();
  notificationAccess = access;
  for (const item of items) notification(item);
  notificationMessage();
}

function removeNotification(id) {
  notifications.get(id)?.remove();
  notifications.delete(id);
  notificationMessage();
}

function notification(event) {
  removeNotification(event.id);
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
  notifications.set(event.id, item);
  if (notifications.size > 100) removeNotification(notifications.keys().next().value);
  notificationMessage();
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
    if (event.type === "notification_removed") removeNotification(event.id);
    if (event.type === "notification_snapshot") replaceNotifications(event.items, event.ready);
  };
  events.onerror = () => connection(false);
}

function changeView() {
  syncGallery(true);
  if (!failed && !request && online) {
    message.textContent = rendered.size || moreAvailable ? "" : "No shared photos or videos found.";
  }
  requestAnimationFrame(maybeLoad);
}

refresh.onclick = () => {
  folderIndexComplete = false;
  load(true);
};
findFoldersButton.onclick = findFolders;
folderChoice.onchange = () => {
  if (nativeFolderIndex && online) load(true);
  else changeView();
};
limitChoice.onchange = changeView;
new IntersectionObserver(maybeLoad, { rootMargin: `${preloadDistance}px 0px` }).observe(scrollEnd);
start().catch(() => {
  status.textContent = "Admin access required";
  access.hidden = false;
});
