const hosts = ["mypikpak.com", "mypikpak.net", "pikpak.me", "pikpakdrive.com", "pickpackapp.com"];

function pikoShareLink(raw) {
  let url;
  try {
    url = new URL(raw);
  } catch {
    return null;
  }
  if (url.protocol !== "https:" || url.username || url.password || url.port ||
      !hosts.some(host => url.hostname === host || url.hostname.endsWith("." + host))) return null;
  const share = /^\/s\/([A-Za-z0-9_-]{1,128})\/?$/.exec(url.pathname);
  if (!share) return null;
  const code = ["pwd", "passcode", "pass_code"]
      .map(name => url.searchParams.get(name))
      .find(value => value && /^[A-Za-z0-9]{4,10}$/.test(value));
  return "piko-share://open/" + share[1] + (code ? "?pwd=" + code : "");
}

if (typeof chrome !== "undefined" && chrome.tabs) {
  chrome.tabs.query({active: true, currentWindow: true}).then(([tab]) => {
    const link = pikoShareLink(tab?.url);
    if (link) {
      const open = document.getElementById("open");
      open.href = link;
      open.hidden = false;
      document.getElementById("status").hidden = true;
    } else {
      document.getElementById("status").textContent = "当前页面不是 PikPak 分享页。";
    }
  });
}
