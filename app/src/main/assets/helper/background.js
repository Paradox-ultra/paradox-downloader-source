// Answers the app's questions that need the browser itself, such as the cookies for a download.
const port = browser.runtime.connectNative("browser");
port.onMessage.addListener(async (m) => {
  if (m.type === "cookies") {
    let cookie = "";
    try {
      const list = await browser.cookies.getAll({ url: m.url });
      cookie = list.map((c) => c.name + "=" + c.value).join("; ");
    } catch (e) {
      // No cookies for this address.
    }
    port.postMessage({ id: m.id, cookie });
  }
});
