import { FlatCompat } from "@eslint/eslintrc";
import { dirname } from "path";
import { fileURLToPath } from "url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = dirname(__filename);

const compat = new FlatCompat({
  baseDirectory: __dirname,
});

// `next lint` 는 Next 16 에서 없어진다 — ESLint CLI(`eslint .`)로 돌리므로 빌드·테스트 산출물은 직접 뺀다.
const eslintConfig = [
  { ignores: [".next/**", "out/**", "playwright-report/**", "test-results/**", "next-env.d.ts"] },
  ...compat.extends("next/core-web-vitals", "next/typescript"),
];

export default eslintConfig;
