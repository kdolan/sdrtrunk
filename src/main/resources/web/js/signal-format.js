// What the Signals page says about a signal: its name, type, place and certainty, and the small charts in its rows
import {el} from './format.js';

export const HOUR_MS = 3600000;
export const DAY_MS = 24 * HOUR_MS;
export const FULL_STRENGTH_DB = 60;

export const LISTINGS = {
  MATCH: ['Matches listing', 'ok', 'Agrees with its Radio Reference listing, also in its tone or code'],
  LIKELY: ['Probably listed', 'ok', 'The same kind of signal as listed, without a tone or code to prove it'],
  PARTIAL: ['Partly matches', 'warn', 'Agrees with its listing in part'],
  MISMATCH: ['Differs', 'bad', 'The frequency is listed as something else'],
  LISTED: ['Frequency listed', '', 'The frequency is listed, but the signal hasn’t been identified yet'],
  NOT_LISTED: ['Not listed', 'new', 'Radio Reference lists nothing here within 50 miles']
};
const TYPES = [['P25', /^P25/], ['DMR', /^(DMR|MOTOTRBO)/], ['NXDN', /^NXDN/], ['Analog FM', /^(Analog|NBFM)/],
  ['Pager', /^(POCSAG|FLEX)/], ['Data', /FFSK|AFSK|AIS|APRS/]];
const PROTOCOLS = {'P25 Phase 1 C4FM': 'P25', 'P25 Phase 1 LSM': 'P25 simulcast',
  'P25 Mixed Phase 1/2': 'P25 Phase 1 and 2', '1200 Baud FFSK': 'Data 1200 baud'};

export const mainUser = (signal) => signal.users.find((user) => !user.doubtful) || signal.users[0];
export const listingOf = (signal) => signal.users.length ? mainUser(signal).listing : signal.listing;

// A match on the kind of signal alone isn't proof: only a tone or code is
export function statusOf(listing) {
  return listing?.status === 'MATCH' && !listing.agreements.some((text) => !/^(Protocol|Analog voice channel)/.test(text)) ?
    'LIKELY' : listing?.status;
}

export const status = (signal) => statusOf(listingOf(signal));
export const duty = (signal) => signal.observedMs > 0 ? signal.activeMs / signal.observedMs : 0;
export const megahertz = (hz) => (hz / 1e6).toFixed(4);
export const hourLabel = (hour) => String(hour).padStart(2, '0') + ':00';
export const plural = (count, word) => count.toLocaleString() + ' ' + word + (count === 1 ? '' : 's');
export const protocolName = (user) => PROTOCOLS[user.protocol] || user.protocol;

export function type(signal) {
  const protocol = mainUser(signal)?.protocol;
  return protocol ? (TYPES.find(([, pattern]) => pattern.test(protocol)) || ['Other'])[0] : 'Unidentified';
}

export function codeName(code) {
  return code ? code.replace(/^Color Code (DCC:)?/, 'Color code ').replace(/^CTCSS (.*)/, 'Tone $1 Hz') : null;
}

// Where a listing is: the place, and what the place is in
export function place(listing) {
  if (!listing?.source) {
    return null;
  }
  const parts = listing.source.split(' › ').filter((part) => part !== 'Municipalities');
  return parts.length > 1 ? [parts.at(-1), parts.slice(0, -1).join(', ')] : [parts[0], ''];
}

export function listedAs(listing) {
  return [place(listing)?.[0], listing.title].filter(Boolean).join(' ');
}

// The user's own name, or the listing's when the signal agrees with it.  Otherwise it may be someone else.
export function name(signal) {
  const listing = listingOf(signal);
  if (signal.label) {
    return signal.label;
  }
  if (status(signal) === 'MATCH' && listing.title) {
    return listedAs(listing);
  }
  if (status(signal) === 'LIKELY' && listing.title) {
    return 'Probably ' + listedAs(listing);
  }
  const kind = {'Analog FM': 'analog FM user', Pager: 'pager', Data: 'data user', Other: 'user'}[type(signal)] ||
    type(signal) + ' user';
  return signal.users.length ? 'Unknown ' + kind : 'Unidentified signal';
}

export function subtitle(signal) {
  const listing = listingOf(signal);
  if (signal.quality !== 'RELIABLE' && signal.doubt) {
    return signal.doubt;
  }
  if (listing?.title && (signal.label || !['MATCH', 'LIKELY'].includes(status(signal)))) {
    return 'Listed as ' + listedAs(listing);
  }
  return place(listing)?.[1] || '';
}

export function percent(value) {
  if (value <= 0) {
    return '–';
  }
  return value < 0.01 ? '<1%' : Math.round(value * 100) + '%';
}

export function amount(ms) {
  const minutes = ms / 60000;
  if (minutes < 1) {
    return Math.round(ms / 1000) + ' s';
  }
  return minutes < 90 ? Math.round(minutes) + ' min' : (minutes / 60).toFixed(1) + ' h';
}

export function ago(ms) {
  const minutes = Math.round((Date.now() - ms) / 60000);
  if (minutes < 1) {
    return 'Just now';
  }
  if (minutes < 60) {
    return minutes + ' min ago';
  }
  const hours = Math.round(minutes / 60);
  return hours < 48 ? hours + ' h ago' : Math.round(hours / 24) + ' days ago';
}

export function badge(listing) {
  if (!listing) {
    return null;
  }
  const [label, kind, title] = LISTINGS[statusOf(listing)] || [listing.status, '', ''];
  return el('span', {class: 'listing ' + kind, text: label, title});
}

// A day at a glance: one cell for each hour, stronger when the signal was on the air more
export function dayStrip(hours) {
  const most = Math.max(...(hours || [0]));
  if (!most) {
    return el('span', {class: 'note', text: '–'});
  }
  const busiest = hourLabel(hours.indexOf(most));
  const strip = el('span', {class: 'day-strip', role: 'img', title: 'Midnight to midnight.  Busiest at ' + busiest,
    'aria-label': 'Busiest at ' + busiest});
  for (const value of hours) {
    const cell = el('i');
    cell.style.opacity = value ? 0.2 + 0.8 * value / most : 0;
    strip.append(el('b', {}, cell));
  }
  return strip;
}

export function strengthBar(snr) {
  if (snr === null) {
    return el('span', {class: 'note', text: '–'});
  }
  const fill = el('i');
  fill.style.width = Math.max(4, Math.min(100, snr / FULL_STRENGTH_DB * 100)) + '%';
  return el('span', {class: 'strength'}, el('span', {class: 'strength-bar', 'aria-hidden': 'true'}, fill),
    Math.round(snr) + ' dB');
}

// Time on the air by hour of the day over the last 30 days
export function activityChart(activity) {
  const hours = Array(24).fill(0);
  for (const hour of activity || []) {
    hours[new Date(hour.start).getHours()] += hour.activeMs;
  }
  const most = Math.max(...hours);
  if (!most) {
    return null;
  }
  const busiest = hourLabel(hours.indexOf(most));
  return el('figure', {class: 'signal-hours'},
    el('figcaption', {}, el('strong', {text: 'Time of day'}),
      el('span', {class: 'note', text: ' Busiest around ' + busiest + ', last 30 days'})),
    el('div', {class: 'bars', role: 'img', 'aria-label': 'Time on the air by hour of the day.  Busiest at ' + busiest},
      ...hours.map((value, hour) => {
        const bar = el('i');
        bar.style.height = (value ? Math.max(3, value / most * 100) : 0) + '%';
        return el('span', {title: hourLabel(hour) + ': ' + amount(value)}, bar);
      })),
    el('div', {class: 'bar-labels', 'aria-hidden': 'true'}, ...['Midnight', '6 am', 'Noon', '6 pm', 'Midnight']
      .map((text) => el('span', {text}))));
}

// The list as a spreadsheet file.  A leading = + - or @ would run as a formula.
export function csv(signals) {
  const quote = (value) => '"' + String(value ?? '').replace(/^[=+\-@]/, "'$&").replaceAll('"', '""') + '"';
  const lines = [['MHz', 'Who', 'Protocol', 'Code', 'Radio Reference', 'Listed as', 'Your channels', 'On air %',
    'Strength dB', 'First heard', 'Last heard', 'Certainty', 'Notes'], ...signals.map((signal) => {
    const listing = listingOf(signal);
    const user = mainUser(signal);
    return [megahertz(signal.frequency), name(signal), user?.protocol, user?.code, LISTINGS[status(signal)]?.[0],
      listing?.title ? listedAs(listing) : '', signal.channels.join('; '), (duty(signal) * 100).toFixed(1),
      signal.peakSnrDb === null ? '' : Math.round(signal.peakSnrDb), new Date(signal.firstSeen).toISOString(),
      new Date(signal.lastSeen).toISOString(), signal.quality.toLowerCase(), signal.notes];
  })];
  return '﻿' + lines.map((line) => line.map(quote).join(',')).join('\r\n');
}
