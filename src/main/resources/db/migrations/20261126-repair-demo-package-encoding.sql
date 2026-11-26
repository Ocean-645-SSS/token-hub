SET NAMES utf8mb4;
USE tokenhub;

UPDATE token_package
SET name = 'GPT-4o Mini 开发包',
    description = '适合日常开发与原型验证。',
    suitable_scenario = '代码补全,聊天机器人',
    catalog_version = catalog_version + 1
WHERE model_code = 'gpt-4o-mini'
  AND HEX(name) = '4750542D346F204D696E6920C3A5C2BCE282ACC3A5C28FE28098C3A5C592E280A6';

UPDATE token_package
SET name = 'GPT-4o 专业包',
    description = '适合高质量推理与生产集成。',
    suitable_scenario = '复杂问答,内容生成',
    catalog_version = catalog_version + 1
WHERE model_code = 'gpt-4o'
  AND HEX(name) = '4750542D346F20C3A4C2B8E2809CC3A4C2B8C5A1C3A5C592E280A6';
