-- 项目改名后桌面镜像也换了名字。只改仍在使用默认镜像的，自己指定过镜像的不动。
UPDATE sys_config SET config_value = 'deskberth-desktop:3'
WHERE config_key = 'desktop.image.default' AND config_value ~ '^[a-z]+-desktop:3$';
