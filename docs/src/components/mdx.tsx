import defaultMdxComponents from "fumadocs-ui/mdx";
import type { MDXComponents } from "mdx/types";

import { CommandLine } from "./command-line";
import { CommandList } from "./command-list";
import { CommandSection } from "./command-section";
import { Mermaid } from "./mdx/mermaid";
import { RepoFileGenerator } from "./repo-file-generator";

export function getMDXComponents(components?: MDXComponents) {
    return {
        ...defaultMdxComponents,
        Mermaid,
        CommandLine,
        CommandSection,
        CommandList,
        RepoFileGenerator,
        ...components,
    } satisfies MDXComponents;
}

export const useMDXComponents = getMDXComponents;

declare global {
    type MDXProvidedComponents = ReturnType<typeof getMDXComponents>;
}