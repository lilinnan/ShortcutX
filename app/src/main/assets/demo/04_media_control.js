// @name 盲操媒体切歌
// @description 锁屏时切下一首，亮屏解锁时播放/暂停

function main(ctx) {
    api.device.vibrate(30);
    if (ctx.isScreenLocked) {
        api.media.next();
        api.toast("下一首");
    } else {
        api.media.playPause();
        api.toast("播放 / 暂停");
    }
}
