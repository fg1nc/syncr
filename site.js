const $ = (s) => document.querySelector(s);
const modes = document.querySelectorAll(".modes button");
function selectMode(id) {
  modes.forEach((b) => {
    const key = b.getAttribute("aria-controls");
    b.setAttribute("aria-pressed", String(key === id));
    document.getElementById(key).hidden = key !== id;
  });
}
modes.forEach((b) => (b.onclick = () => selectMode(b.getAttribute("aria-controls"))));
$(".modes").hidden = false;
selectMode("direct");
document.querySelectorAll(".bar button").forEach((b) => {
  b.hidden = false;
  b.onclick = async () => {
    const el = b.closest(".editor").querySelector("code");
    try {
      await navigator.clipboard.writeText(el.textContent);
      b.textContent = "Copié !";
    } catch {
      getSelection().selectAllChildren(el);
      b.textContent = "Texte sélectionné";
    }
    setTimeout(() => (b.textContent = "Copier"), 2200);
  };
});
