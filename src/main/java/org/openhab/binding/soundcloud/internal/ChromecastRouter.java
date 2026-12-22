package org.openhab.binding.soundcloud.internal;

import java.util.Iterator;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.player.CastMonitor;
import org.openhab.core.events.EventPublisher;
import org.openhab.core.items.Item;
import org.openhab.core.items.ItemNotFoundException;
import org.openhab.core.items.ItemRegistry;
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.link.ItemChannelLinkRegistry;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends commands to the selected Chromecast and reads its state.
 *
 * The target is the name of the playuri item of the Chromecast (channel chromecast-target). Its channel link leads to
 * the Chromecast thing, the other items are found through the links of the channels of this thing.
 */
@NonNullByDefault
public class ChromecastRouter {

    public static final String CC_PLAYURI = "playuri";
    public static final String CC_CONTROL = "control";
    public static final String CC_STOP = "stop";
    public static final String CC_VOLUME = "volume";
    public static final String CC_MUTE = "mute";
    // optional, they make the playback state exact
    public static final String CC_IDLING = "idling";
    public static final String CC_APP_ID = "appId";
    public static final String CC_CURRENT_TIME = "currentTime";

    private final Logger logger = LoggerFactory.getLogger(ChromecastRouter.class);
    private final ItemChannelLinkRegistry linkRegistry;
    private final ItemRegistry itemRegistry;
    private final EventPublisher eventPublisher;

    public ChromecastRouter(ItemChannelLinkRegistry linkRegistry, ItemRegistry itemRegistry,
            EventPublisher eventPublisher) {
        this.linkRegistry = linkRegistry;
        this.itemRegistry = itemRegistry;
        this.eventPublisher = eventPublisher;
    }

    /** Chromecast thing behind the target item, or null if the item is not linked. */
    public @Nullable ThingUID resolveThing(@Nullable String targetItem) {
        if (targetItem == null || targetItem.isBlank()) {
            return null;
        }
        Iterator<ChannelUID> it = linkRegistry.getBoundChannels(targetItem).iterator();
        return it.hasNext() ? it.next().getThingUID() : null;
    }

    /** Item linked to the channel {@code channelId} of the Chromecast. */
    public @Nullable String resolveItem(@Nullable String targetItem, String channelId) {
        if (CC_PLAYURI.equals(channelId) && targetItem != null && !targetItem.isBlank()) {
            return targetItem;
        }
        ThingUID thingUID = resolveThing(targetItem);
        if (thingUID == null) {
            return null;
        }
        Set<String> names = linkRegistry.getLinkedItemNames(new ChannelUID(thingUID, channelId));
        return names.isEmpty() ? null : names.iterator().next();
    }

    /** Sends a command to the matching item of the selected Chromecast. */
    public boolean send(@Nullable String targetItem, String channelId, Command command) {
        String itemName = resolveItem(targetItem, channelId);
        if (itemName == null) {
            logger.debug("No item for Chromecast channel '{}' (target {})", channelId, targetItem);
            return false;
        }
        eventPublisher.post(ItemEventFactory.createCommandEvent(itemName, command));
        logger.debug("Chromecast: {} -> {} ({})", channelId, itemName, command);
        return true;
    }

    /** Current state of the matching Chromecast item, or null. */
    public @Nullable State state(@Nullable String targetItem, String channelId) {
        String itemName = resolveItem(targetItem, channelId);
        if (itemName == null) {
            return null;
        }
        try {
            Item item = itemRegistry.getItem(itemName);
            return item.getState();
        } catch (ItemNotFoundException e) {
            return null;
        }
    }

    /** Playback state of the selected Chromecast as far as its channels are linked to items. */
    public CastMonitor.Snapshot snapshot(@Nullable String targetItem) {
        return new CastMonitor.Snapshot(state(targetItem, CC_CONTROL), state(targetItem, CC_IDLING),
                state(targetItem, CC_APP_ID), state(targetItem, CC_CURRENT_TIME));
    }
}
