// SoundCloud Chromecast switch (optional)
// Trigger: Item State Change on SC_CCTarget (item linked to player#chromecast-target)
//
// When you pick another Chromecast while a track is playing or paused, the old device is stopped
// and playback continues on the new one at the same position. Works for every Chromecast:
// the items are found through the channel links of the Chromecast thing, no device list needed.
// Needs SC_State (player#playback-state) and SC_Elapsed (player#elapsed-time) from the item example.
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
    console.warn('SoundCloud switch: ' + newTarget + ' is not online');
    return;
  }

  var stopItem = oldThing ? linked(oldThing, 'stop') : null;
  if (stopItem) items.getItem(stopItem).sendCommand('ON');

  if (playback === 'PLAYING') {
    console.info('SoundCloud switch: continuing on ' + newTarget);
    cache.private.put('timer', setTimeout(function () {
      if (String(items.getItem('SC_State').state) !== 'PLAYING') return;
      var seconds = Math.round(parseFloat(items.getItem('SC_Elapsed').state) || 0);
      // Seek command: the binding sends the stream from this position to the new target
      items.getItem('SC_Elapsed').sendCommand(String(seconds));
    }, 1500));
  } else {
    // Paused: nothing is loaded on the new device, Play starts the track there again.
    // Anything else that plays there is not stopped.
    var control = linked(newThing, 'control');
    if (!control || String(items.getItem(control).state) !== 'PLAY') {
      items.getItem('SC_State').sendCommand('STOP');
    }
  }
})();
