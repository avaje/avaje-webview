import { countVisit } from './visits.js';

document.getElementById('origin').textContent = location.origin;

const greeting = await fetch('data/greeting.json').then(response => response.json());
document.getElementById('greeting').textContent = greeting.text;

document.getElementById('visits').textContent = countVisit();

const time = await fetch('/api/time').then(response => response.text());
document.getElementById('time').textContent = time;
