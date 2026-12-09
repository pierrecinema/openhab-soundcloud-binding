// SoundCloud Chromecast switch (optional)
// Trigger: Item State Change on SC_CCTarget (item linked to player#chromecast-target)
//
// When you pick another Chromecast while a track is playing or paused, the old device is stopped
// and playback continues on the new one at the same position. Works for every Chromecast:
// the items are found through the channel links of the Chromecast thing, no device list needed.
// Needs SC_State (player#playback-state) and SC_Elapsed (player#elapsed-time) from the item example.
// Wird ein anderer Chromecast gewählt, stoppt das alte Gerät und die Wiedergabe läuft auf dem
// neuen an derselben Stelle weiter. Gilt für alle Chromecasts: Die Items werden über die
// Channel-Links des Things gefunden, es gibt keine feste Geräteliste.
(function () {
  var reg = osgi.getService('org.openhab.core.thing.link.ItemChannelLinkRegistry');
  var ChannelUID = Java.type('org.openhab.core.thing.ChannelUID');
  function thingOf(name) {
    var it = reg.getBoundChannels(name).iterator();
    return it.hasNext() ? it.next().getThingUID().toString() : null;
  }
  function linked(thing, channel) {
    var it = reg.getLinkedItemNames(new ChannelUID(thing + ':' + channel)).iterator();
    return it.hasNext() ? String(it.next()) : null;
  }

  var pending = cache.private.get('timer');
  if (pending) clearTimeout(pending);

  var oldThing = thingOf(String(event.oldState));
  var newTarget = String(event.newState);
  var newThing = thingOf(newTarget);
  if (!newThing || oldThing === newThing) return;

  var playback = String(items.getItem('SC_State').state);
  if (playback !== 'PLAYING' && playback !== 'PAUSED') return;
  if (String(things.getThing(newThing).status) !== 'ONLINE') {
    console.warn('SoundCloud Wechsel: ' + newTarget + ' ist nicht online');
    return;
  }

  var stopItem = oldThing ? linked(oldThing, 'stop') : null;
  if (stopItem) items.getItem(stopItem).sendCommand('ON');

  if (playback === 'PLAYING') {
    console.info('SoundCloud Wechsel: weiter auf ' + newTarget);
    cache.private.put('timer', setTimeout(function () {
      if (String(items.getItem('SC_State').state) !== 'PLAYING') return;
      var seconds = Math.round(parseFloat(items.getItem('SC_Elapsed').state) || 0);
      // Sprung-Befehl: das Binding schickt den Stream ab dieser Stelle an das neue Ziel
      items.getItem('SC_Elapsed').sendCommand(String(seconds));
    }, 1500));
  } else {
    // Pausiert: auf dem neuen Gerät ist nichts geladen, Play soll den Titel dort neu starten.
    // Läuft dort etwas anderes, wird es nicht gestoppt.
    var control = linked(newThing, 'control');
    if (!control || String(items.getItem(control).state) !== 'PLAY') {
      items.getItem('SC_State').sendCommand('STOP');
    }
  }
})();
