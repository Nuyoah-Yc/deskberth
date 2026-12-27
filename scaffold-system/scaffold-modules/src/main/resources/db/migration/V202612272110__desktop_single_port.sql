-- 网站和桌面共用一个端口，能打开网站的设备就能打开桌面，不再单独设置「谁可以打开」。
ALTER TABLE desktop_instance DROP COLUMN lan_access;
