// Gives the app the current page's HTML when it asks ("Scan links").
const port = browser.runtime.connectNative("browser");
port.onMessage.addListener((m) => {
  if (m.type === "html") {
    let html = "";
    try {
      html = document.documentElement.outerHTML.slice(0, 800000);
    } catch (e) {
      // Leave it empty.
    }
    port.postMessage({ id: m.id, html, url: location.href });
  }
});
