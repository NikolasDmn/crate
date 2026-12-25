const form = document.getElementById("login");
const error = document.getElementById("error");

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  error.textContent = "";
  const { username, password } = Object.fromEntries(new FormData(form));
  try {
    const res = await fetch("/auth/login", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username, password }),
    });
    if (res.ok) return location.replace("/");
    error.textContent = (await res.json()).detail || "Couldn't sign in.";
  } catch {
    error.textContent = "Couldn't reach crate.";
  }
});
