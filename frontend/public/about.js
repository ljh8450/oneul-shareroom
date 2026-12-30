// A local illustration only. Never write to the user's planner or the demo session.
const tasks = document.querySelector('.tasks');
const done = document.querySelector('.landscape b');
const progress = document.querySelector('.landscape progress');
function updatePreview() {
  const count = tasks.querySelectorAll('input:checked').length;
  done.textContent = String(count);
  progress.value = count;
}

tasks.disabled = false;
tasks.addEventListener('change', updatePreview);
window.addEventListener('pageshow', updatePreview);
