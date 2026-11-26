SET NAMES utf8mb4;
USE tokenhub;
UPDATE token_package SET name = REPLACE(name, 'GPT-4o Mini', 'DeepSeek Flash'), model_code = 'deepseek-flash', catalog_version = catalog_version + 1 WHERE model_code = 'gpt-4o-mini' AND name IN ('GPT-4o Mini 开发包', 'GPT-4o Mini 体验包', 'GPT-4o Mini 批量包');
UPDATE token_package SET name = REPLACE(name, 'GPT-4o', 'DeepSeek Pro'), model_code = 'deepseek-v4-pro', catalog_version = catalog_version + 1 WHERE model_code = 'gpt-4o' AND name IN ('GPT-4o 专业包', 'GPT-4o 试用包', 'GPT-4o 团队包');
