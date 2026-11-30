import copy
import json
import logging
import math
import os

_module_log = logging.getLogger(__name__)
import asyncio
import os
import random
import re

from .llm_client import (
    LogCollector,
    Settings,
    assign_node_ids,
    attach_node_content,
    call_model,
    call_model_checked,
    call_model_sync,
    convert_page_to_int,
    count_tokens,
    describe_document,
    extract_json,
    finalize_structure,
    generate_node_summaries,
    insert_preface,
    normalize_page_numbers,
    parse_json_block,
    prepare_desc_input,
    read_doc_title,
    strip_node_content,
    tokenize_pages,
)  # noqa: E501

################### check title in page #########################################################


async def verify_title_in_page(item, page_list, start_index=1, model=None):
    title = item["title"]
    if "physical_index" not in item or item["physical_index"] is None:
        return {"list_index": item.get("list_index"), "answer": "no", "title": title, "page_number": None}

    page_number = item["physical_index"]
    page_text = page_list[page_number - start_index][0]

    prompt = f"""
    Your job is to check if the given section appears or starts in the given page_text.

    Note: do fuzzy matching, ignore any space inconsistency in the page_text.

    The given section title is {title}.
    The given page_text is {page_text}.

    Reply format:
    {{

        "thinking": <why do you think the section appears or starts in the page_text>
        "answer": "yes or no" (yes if the section appears or starts in the page_text, no otherwise)
    }}
    Directly return the final JSON structure. Do not output anything else."""

    response = await call_model(model=model, prompt=prompt)
    response = extract_json(response)
    if "answer" in response:
        answer = response["answer"]
    else:
        answer = "no"
    return {"list_index": item["list_index"], "answer": answer, "title": title, "page_number": page_number}


async def verify_title_at_start(title, page_text, model=None, logger=None):
    prompt = f"""
    You will be given the current section title and the current page_text.
    Your job is to check if the current section starts in the beginning of the given page_text.
    If there are other contents before the current section title, then the current section does not start in
        the beginning of the given page_text.
    If the current section title is the first content in the given page_text, then the current section starts
        in the beginning of the given page_text.

    Note: do fuzzy matching, ignore any space inconsistency in the page_text.

    The given section title is {title}.
    The given page_text is {page_text}.

    reply format:
    {{
        "thinking": <why do you think the section appears or starts in the page_text>
        "start_begin": "yes or no" (yes if the section starts in the beginning of the page_text, no otherwise)
    }}
    Directly return the final JSON structure. Do not output anything else."""

    response = await call_model(model=model, prompt=prompt)
    response = extract_json(response)
    if logger:
        logger.info(f"Response: {response}")
    return response.get("start_begin", "no")


async def verify_title_at_start_batch(structure, page_list, model=None, logger=None):
    if logger:
        logger.info("Checking title appearance in start concurrently")

    # skip items without physical_index
    for item in structure:
        if item.get("physical_index") is None:
            item["appear_start"] = "no"

    # only for items with valid physical_index
    tasks = []
    valid_items = []
    for item in structure:
        if item.get("physical_index") is not None:
            page_text = page_list[item["physical_index"] - 1][0]
            tasks.append(verify_title_at_start(item["title"], page_text, model=model, logger=logger))
            valid_items.append(item)

    results = await asyncio.gather(*tasks, return_exceptions=True)
    for item, result in zip(valid_items, results):
        if isinstance(result, Exception):
            if logger:
                logger.error(f"Error checking start for {item['title']}: {result}")
            item["appear_start"] = "no"
        else:
            item["appear_start"] = result

    return structure


def detect_toc_page(content, model=None):
    logger = _module_log
    prompt = f"""
    Your job is to detect if there is a table of content provided in the given text.

    Given text: {content}

    return the following JSON format:
    {{
        "thinking": <why do you think there is a table of content in the given text>,
        "toc_detected": "<yes or no>"
    }}

    Directly return the final JSON structure. Do not output anything else.
    Please note: abstract, summary, notation list, figure list, table list, etc. are not table of contents."""

    try:
        response = call_model_sync(model=model, prompt=prompt)
        json_content = extract_json(response)
        if "toc_detected" in json_content:
            return json_content["toc_detected"]
        else:
            # 如果没有toc_detected字段，尝试从响应中提取yes / no
            response_lower = response.lower()
            if "yes" in response_lower:
                return "yes"
            elif "no" in response_lower:
                return "no"
            else:
                return "no"  # 默认返回no
    except Exception as e:
        logger.error(f"TOC detection failed: {e}")
        return "no"  # 出错时默认返回no


def verify_toc_completeness(content, toc, model=None):
    logger = _module_log
    prompt = f"""
    You are given a partial document  and a  table of contents.
    Your job is to check if the  table of contents is complete, which it contains all the main sections in
        the partial document.

    Reply format:
    {{
        "thinking": <why do you think the table of contents is complete or not>,
        "completed": "yes" or "no"
    }}
    Directly return the final JSON structure. Do not output anything else."""

    try:
        prompt = prompt + "\n Document: \n" + content + "\n Table of contents: \n" + toc
        response = call_model_sync(model=model, prompt=prompt)
        json_content = extract_json(response)
        if "completed" in json_content:
            return json_content["completed"]
        else:
            # 如果没有completed字段，尝试从响应中提取yes / no
            response_lower = response.lower()
            if "yes" in response_lower:
                return "yes"
            elif "no" in response_lower:
                return "no"
            else:
                return "no"  # 默认返回no
    except Exception as e:
        logger.error(f"TOC completeness check failed: {e}")
        return "no"  # 出错时默认返回no


def verify_transform_completeness(content, toc, model=None):
    logger = _module_log
    prompt = f"""
    You are given a raw table of contents and a  table of contents.
    Your job is to check if the  table of contents is complete.

    Reply format:
    {{
        "thinking": <why do you think the cleaned table of contents is complete or not>,
        "completed": "yes" or "no"
    }}
    Directly return the final JSON structure. Do not output anything else."""

    try:
        prompt = prompt + "\n Raw Table of contents: \n" + content + "\n Cleaned Table of contents: \n" + toc
        response = call_model_sync(model=model, prompt=prompt)
        json_content = extract_json(response)
        if "completed" in json_content:
            return json_content["completed"]
        else:
            # 如果没有completed字段，尝试从响应中提取yes / no
            response_lower = response.lower()
            if "yes" in response_lower:
                return "yes"
            elif "no" in response_lower:
                return "no"
            else:
                return "no"  # 默认返回no
    except Exception as e:
        logger.error(f"TOC transformation check failed: {e}")
        return "no"  # 出错时默认返回no


def read_toc_content(content, model=None):
    logger = _module_log
    prompt = f"""
    Your job is to extract the full table of contents from the given text, replace ... with:

    Given text: {content}

    Directly return the full table of contents content. Do not output anything else."""

    try:
        response, finish_reason = call_model_checked(model=model, prompt=prompt)

        if response == "Error":
            return content  # 如果API调用失败，返回原始内容

        if_complete = verify_transform_completeness(content, response, model)
        if if_complete == "yes" and finish_reason == "stop":
            return response

        conversation_log = [
            {"role": "user", "content": prompt},
            {"role": "assistant", "content": response},
        ]
        prompt = (
            f"please continue the generation of table of contents, directly output the remaining part of the structure"
        )
        new_response, finish_reason = call_model_checked(model=model, prompt=prompt, conversation_log=conversation_log)

        if new_response == "Error":
            return response  # 如果API调用失败，返回当前响应

        response = response + new_response
        if_complete = verify_transform_completeness(content, response, model)

        retry_count = 0
        max_retries = 5

        while not (if_complete == "yes" and finish_reason == "stop") and retry_count < max_retries:
            conversation_log = [
                {"role": "user", "content": prompt},
                {"role": "assistant", "content": response},
            ]
            prompt = (
                f"please continue the generation of table of contents, "
                f"directly output the remaining part of the structure"
            )
            new_response, finish_reason = call_model_checked(
                model=model, prompt=prompt, conversation_log=conversation_log
            )

            if new_response == "Error":
                break  # 如果API调用失败，停止重试

            response = response + new_response
            if_complete = verify_transform_completeness(content, response, model)
            retry_count += 1

        return response
    except Exception as e:
        logger.error(f"TOC extraction failed: {e}")
        return content  # 出错时返回原始内容


def detect_page_labels(toc_content, model=None):
    logger = _module_log
    logger.info("start detect_page_labels")
    prompt = f"""
    You will be given a table of contents.

    Your job is to detect if there are page numbers / indices given within the table of contents.

    Given text: {toc_content}

    Reply format:
    {{
        "thinking": <why do you think there are page numbers / indices given within the table of contents>,
        "page_index_given_in_toc": "<yes or no>"
    }}
    Directly return the final JSON structure. Do not output anything else."""

    try:
        response = call_model_sync(model=model, prompt=prompt)
        json_content = extract_json(response)
        if "page_index_given_in_toc" in json_content:
            return json_content["page_index_given_in_toc"]
        else:
            # 如果没有page_index_given_in_toc字段，尝试从响应中提取yes / no
            response_lower = response.lower()
            if "yes" in response_lower:
                return "yes"
            elif "no" in response_lower:
                return "no"
            else:
                return "no"  # 默认返回no
    except Exception as e:
        logger.error(f"Page index detection failed: {e}")
        return "no"  # 出错时默认返回no


def parse_toc_sections(page_list, toc_page_list, model):

    def transform_dots_to_colon(text):
        text = re.sub(r"\.{5, }", ": ", text)
        # Handle dots separated by spaces
        text = re.sub(r"(?: \. ){5, }\.?", ": ", text)
        return text

    toc_content = ""
    for pg_idx in toc_page_list:
        toc_content += page_list[pg_idx][0]
    toc_content = transform_dots_to_colon(toc_content)
    has_page_index = detect_page_labels(toc_content, model=model)

    return {"toc_content": toc_content, "page_index_given_in_toc": has_page_index}


def map_page_indices(toc, content, model=None):
    logger = _module_log
    logger.info("start map_page_indices")
    tob_extractor_prompt = """
    You are given a table of contents in a json format and several pages of a document, your job is to add
        the physical_index to the table of contents in the json format.

    The provided pages contains tags like <physical_index_X> and <physical_index_X> to indicate the physical
        location of the page X.

    The structure variable is the numeric system which represents the index of the hierarchy section in the
        table of contents. For example, the first section has structure index 1,
        the first subsection has structure index 1.1, the second subsection has structure index 1.2, etc.

    The response should be in the following JSON format:
    [
        {
            "structure": <structure index, "x.x.x" or None> (string),
            "title": <title of the section>,
            "physical_index": "<physical_index_X>" (keep the format)
        },
        ...
    ]

    Only add the physical_index to the sections that are in the provided pages.
    If the section is not in the provided pages, do not add the physical_index to it.
    Directly return the final JSON structure. Do not output anything else."""

    prompt = tob_extractor_prompt + "\nTable of contents: \n" + str(toc) + "\nDocument pages: \n" + content
    response = call_model_sync(model=model, prompt=prompt)
    json_content = extract_json(response)
    return json_content


def structure_toc(toc_content, model=None):
    logger = _module_log
    logger.info("start structure_toc")
    init_prompt = """
    You are given a table of contents, You job is to transform the whole table of content into a JSON format
        included table_of_contents.

    structure is the numeric system which represents the index of the hierarchy section in the table of
        contents. For example, the first section has structure index 1, the first subsection has structure index 1.1,
        the second subsection has structure index 1.2, etc.

    The response should be in the following JSON format:
    {
    table_of_contents: [
        {
            "structure": <structure index, "x.x.x" or None> (string),
            "title": <title of the section>,
            "page": <page number or None>,
        },
        ...
        ],
    }
    You should transform the full table of contents in one go.
    Directly return the final JSON structure, do not output anything else. """

    prompt = init_prompt + "\n Given table of contents\n: " + toc_content
    last_complete, finish_reason = call_model_checked(model=model, prompt=prompt)
    if_complete = verify_transform_completeness(toc_content, last_complete, model)
    if if_complete == "yes" and finish_reason == "stop":
        last_complete = extract_json(last_complete)
        cleaned_response = convert_page_to_int(last_complete["table_of_contents"])
        return cleaned_response

    last_complete = parse_json_block(last_complete)
    while not (if_complete == "yes" and finish_reason == "stop"):
        position = last_complete.rfind("}")
        if position != -1:
            last_complete = last_complete[: position + 2]
        prompt = f"""
        Your task is to continue the table of contents json structure, directly output the remaining part of
        the json structure.
        The response should be in the following JSON format:

        The raw table of contents json structure is:
        {toc_content}

        The incomplete transformed table of contents json structure is:
        {last_complete}

        Please continue the json structure, directly output the remaining part of the json structure."""

        new_complete, finish_reason = call_model_checked(model=model, prompt=prompt)

        if new_complete.startswith("```json"):
            new_complete = parse_json_block(new_complete)
            last_complete = last_complete + new_complete

        if_complete = verify_transform_completeness(toc_content, last_complete, model)

    last_complete = json.loads(last_complete)

    cleaned_response = convert_page_to_int(last_complete["table_of_contents"])
    return cleaned_response


def locate_toc_pages(start_page_index, page_list, opt, logger=None):
    if logger is None:
        logger = _module_log
    logger.info("start locate_toc_pages")
    last_page_is_yes = False
    toc_page_list = []
    i = start_page_index

    while i < len(page_list):
        # Only check beyond max_pages if we're still finding TOC pages
        if i >= opt.toc_check_page_num and not last_page_is_yes:
            break
        detected_result = detect_toc_page(page_list[i][0], model=opt.model)
        if detected_result == "yes":
            if logger:
                logger.info(f"Page {i} has toc")
            toc_page_list.append(i)
            last_page_is_yes = True
        elif detected_result == "no" and last_page_is_yes:
            if logger:
                logger.info(f"Found the last page with toc: {i - 1}")
            break
        i += 1

    if not toc_page_list and logger:
        logger.info("No toc found")

    return toc_page_list


def remove_page_number(data):
    if isinstance(data, dict):
        data.pop("page_number", None)
        for key in list(data.keys()):
            if "nodes" in key:
                remove_page_number(data[key])
    elif isinstance(data, list):
        for item in data:
            remove_page_number(item)
    return data


def align_page_numbers(toc_page, toc_physical_index, start_page_index):
    pairs = []
    for phy_item in toc_physical_index:
        for page_item in toc_page:
            if phy_item.get("title") == page_item.get("title"):
                physical_index = phy_item.get("physical_index")
                if physical_index is not None and int(physical_index) >= start_page_index:
                    pairs.append(
                        {
                            "title": phy_item.get("title"),
                            "page": page_item.get("page"),
                            "physical_index": physical_index,
                        }
                    )
    return pairs


def compute_offset(pairs):
    differences = []
    for pair in pairs:
        try:
            physical_index = pair["physical_index"]
            page_number = pair["page"]
            difference = physical_index - page_number
            differences.append(difference)
        except (KeyError, TypeError):
            continue

    if not differences:
        return None

    difference_counts = {}
    for diff in differences:
        difference_counts[diff] = difference_counts.get(diff, 0) + 1

    most_common = max(difference_counts.items(), key=lambda x: x[1])[0]

    return most_common


def apply_page_offset(data, offset):
    for i, _ in enumerate(data):
        if data[i].get("page") is not None and isinstance(data[i]["page"], int):
            data[i]["physical_index"] = data[i]["page"] + offset
            del data[i]["page"]

    return data


def page_list_to_group_text(page_contents, token_lengths, max_tokens=20000, overlap_page=1):
    logger = _module_log
    num_tokens = sum(token_lengths)

    if num_tokens <= max_tokens:
        # merge all pages into one text
        page_text = "".join(page_contents)
        return [page_text]

    subsets = []
    current_subset = []
    current_token_count = 0

    expected_parts_num = math.ceil(num_tokens / max_tokens)
    average_tokens_per_part = math.ceil(((num_tokens / expected_parts_num) + max_tokens) / 2)

    for i, (page_content, page_tokens) in enumerate(zip(page_contents, token_lengths)):
        if current_token_count + page_tokens > average_tokens_per_part:
            subsets.append("".join(current_subset))
            # Start new subset from overlap if specified
            overlap_start = max(i - overlap_page, 0)
            current_subset = page_contents[overlap_start:i]
            current_token_count = sum(token_lengths[overlap_start:i])

        # Add current page to the subset
        current_subset.append(page_content)
        current_token_count += page_tokens

    # Add the last subset if it contains any pages
    if current_subset:
        subsets.append("".join(current_subset))

    logger.info("divide page_list to groups %s", len(subsets))
    return subsets


def annotate_page_numbers(part, structure, model=None):
    fill_prompt_seq = """
    You are given an JSON structure of a document and a partial part of the document. Your task is to check
        if the title that is described in the structure is started in the partial given document.

    The provided text contains tags like <physical_index_X> and <physical_index_X> to indicate the physical
        location of the page X.

    If the full target section starts in the partial given document, insert the given JSON structure with the
        "start": "yes", and "start_index": "<physical_index_X>".

    If the full target section does not start in the partial given document, insert "start": "no",  "start_index": None.

    The response should be in the following format.
        [
            {
                "structure": <structure index, "x.x.x" or None> (string),
                "title": <title of the section>,
                "start": "<yes or no>",
                "physical_index": "<physical_index_X> (keep the format)" or None
            },
            ...
        ]
    The given structure contains the result of the previous part, you need to fill the result of the current
        part, do not change the previous result.
    Directly return the final JSON structure. Do not output anything else."""

    prompt = (
        fill_prompt_seq
        + f"\n\nCurrent Partial Document: \n{part}\n\nGiven Structure\n{json.dumps(structure, indent=2)}\n"
    )
    current_json_raw = call_model_sync(model=model, prompt=prompt)
    json_result = extract_json(current_json_raw)

    for item in json_result:
        if "start" in item:
            del item["start"]
    return json_result


def remove_first_physical_index_section(text):
    """
    Removes the first section between <physical_index_X> and <physical_index_X> tags,
    and returns the remaining text.
    """
    pattern = r"<physical_index_\d+>.*?<physical_index_\d+>"
    match = re.search(pattern, text, re.DOTALL)
    if match:
        # Remove the first matched section
        return text.replace(match.group(0), "", 1)
    return text


# add verify completeness


def synthesize_toc_next(toc_content, part, model=None):
    logger = _module_log
    logger.info("start synthesize_toc_next")
    prompt = """
    You are an expert in extracting hierarchical tree structure.
    You are given a tree structure of the previous part and the text of the current part.
    Your task is to continue the tree structure from the previous part to include the current part.

    The structure variable is the numeric system which represents the index of the hierarchy section in the
        table of contents. For example, the first section has structure index 1,
        the first subsection has structure index 1.1, the second subsection has structure index 1.2, etc.

    For the title, you need to extract the original title from the text, only fix the space inconsistency.

    The provided text contains tags like <physical_index_X> and <physical_index_X> to indicate the start and
        end of page X. \

    For the physical_index, you need to extract the physical index of the start of the section from the text.
        Keep the <physical_index_X> format.

    The response should be in the following format.
        [
            {
                "structure": <structure index, "x.x.x"> (string),
                "title": <title of the section, keep the original title>,
                "physical_index": "<physical_index_X> (keep the format)"
            },
            ...
        ]

    Directly return the additional part of the final JSON structure. Do not output anything else."""

    prompt = prompt + "\nGiven text\n: " + part + "\nPrevious tree structure\n: " + json.dumps(toc_content, indent=2)
    response, finish_reason = call_model_checked(model=model, prompt=prompt)

    # 处理API调用失败的情况
    if response == "Error":
        return []  # 返回空列表，避免后续处理出错

    # 处理不同的finish_reason
    if finish_reason == "stop":
        return extract_json(response)
    elif finish_reason == "finished":
        return extract_json(response)
    else:
        # 不再抛出异常，而是返回空列表
        logger.info(f"警告: 生成TOC时finish reason为 {finish_reason}，返回空列表")
        return []


# add verify completeness


def synthesize_toc_start(part, model=None):
    logger = _module_log
    logger.info("start synthesize_toc_start")
    prompt = """
    You are an expert in extracting hierarchical tree structure, your task is to generate the tree structure
        of the document.

    The structure variable is the numeric system which represents the index of the hierarchy section in the
        table of contents. For example, the first section has structure index 1,
        the first subsection has structure index 1.1, the second subsection has structure index 1.2, etc.

    For the title, you need to extract the original title from the text, only fix the space inconsistency.

    The provided text contains tags like <physical_index_X> and <physical_index_X> to indicate the start and
        end of page X.

    For the physical_index, you need to extract the physical index of the start of the section from the text.
        Keep the <physical_index_X> format.

    The response should be in the following format.
        [
            {{
                "structure": <structure index, "x.x.x"> (string),
                "title": <title of the section, keep the original title>,
                "physical_index": "<physical_index_X> (keep the format)"
            }},

        ],


    Directly return the final JSON structure. Do not output anything else."""

    prompt = prompt + "\nGiven text\n: " + part
    response, finish_reason = call_model_checked(model=model, prompt=prompt)

    # 处理API调用失败的情况
    if response == "Error":
        return []  # 返回空列表，避免后续处理出错

    # 处理不同的finish_reason
    if finish_reason == "stop":
        return extract_json(response)
    elif finish_reason == "finished":
        return extract_json(response)
    else:
        # 不再抛出异常，而是返回空列表
        logger.info(f"警告: 生成TOC时finish reason为 {finish_reason}，返回空列表")
        return []


def handle_missing_toc(page_list, start_index=1, model=None, logger=None):
    page_contents = []
    token_lengths = []
    for pg_idx in range(start_index, start_index + len(page_list)):
        page_text = f"<physical_index_{pg_idx}>\n{page_list[pg_idx - start_index][0]}\n<physical_index_{pg_idx}>\n\n"
        page_contents.append(page_text)
        token_lengths.append(count_tokens(page_text, model))
    group_texts = page_list_to_group_text(page_contents, token_lengths)
    logger.info(f"len(group_texts): {len(group_texts)}")

    # 生成TOC
    toc_with_page_number = synthesize_toc_start(group_texts[0], model)
    for group_text in group_texts[1:]:
        toc_with_page_number_additional = synthesize_toc_next(toc_with_page_number, group_text, model)
        toc_with_page_number.extend(toc_with_page_number_additional)
    logger.info(f"generate_toc: {toc_with_page_number}")

    # 如果TOC为空，创建一个默认的TOC结构
    if not toc_with_page_number:
        logger.warning("TOC为空，创建默认结构")
        # 创建一个简单的默认结构，包含整个文档
        toc_with_page_number = [{"structure": "1", "title": "文档内容", "physical_index": start_index}]

    toc_with_page_number = normalize_page_numbers(toc_with_page_number)
    logger.info(f"normalize_page_numbers: {toc_with_page_number}")

    return toc_with_page_number


def handle_unnumbered_toc(toc_content, toc_page_list, page_list, start_index=1, model=None):
    page_contents = []
    token_lengths = []
    toc_content = structure_toc(toc_content, model)
    _module_log.info(f"structure_toc: {toc_content}")
    for pg_idx in range(start_index, start_index + len(page_list)):
        page_text = f"<physical_index_{pg_idx}>\n{page_list[pg_idx - start_index][0]}\n<physical_index_{pg_idx}>\n\n"
        page_contents.append(page_text)
        token_lengths.append(count_tokens(page_text, model))

    group_texts = page_list_to_group_text(page_contents, token_lengths)
    _module_log.info(f"len(group_texts): {len(group_texts)}")

    toc_with_page_number = copy.deepcopy(toc_content)
    for group_text in group_texts:
        toc_with_page_number = annotate_page_numbers(group_text, toc_with_page_number, model)
    _module_log.info(f"annotate_page_numbers: {toc_with_page_number}")

    toc_with_page_number = normalize_page_numbers(toc_with_page_number)
    _module_log.info(f"normalize_page_numbers: {toc_with_page_number}")

    return toc_with_page_number


def handle_numbered_toc(toc_content, toc_page_list, page_list, toc_check_page_num=None, model=None):
    toc_with_page_number = structure_toc(toc_content, model)
    _module_log.info(f"toc_with_page_number: {toc_with_page_number}")

    toc_no_page_number = remove_page_number(copy.deepcopy(toc_with_page_number))

    start_page_index = toc_page_list[-1] + 1
    main_content = ""
    for pg_idx in range(start_page_index, min(start_page_index + toc_check_page_num, len(page_list))):
        tag = f"<physical_index_{pg_idx + 1}>"
        main_content += f"{tag}\n{page_list[pg_idx][0]}\n{tag}\n\n"

    toc_with_physical_index = map_page_indices(toc_no_page_number, main_content, model)
    _module_log.info(f"toc_with_physical_index: {toc_with_physical_index}")

    toc_with_physical_index = normalize_page_numbers(toc_with_physical_index)
    _module_log.info(f"toc_with_physical_index: {toc_with_physical_index}")

    matching_pairs = align_page_numbers(toc_with_page_number, toc_with_physical_index, start_page_index)
    _module_log.info(f"matching_pairs: {matching_pairs}")

    offset = compute_offset(matching_pairs)
    _module_log.info(f"offset: {offset}")

    toc_with_page_number = apply_page_offset(toc_with_page_number, offset)
    _module_log.info(f"toc_with_page_number: {toc_with_page_number}")

    toc_with_page_number = handle_empty_pages(toc_with_page_number, page_list, model=model)
    _module_log.info(f"toc_with_page_number: {toc_with_page_number}")

    return toc_with_page_number


# check if needed to process none page numbers


def handle_empty_pages(toc_items, page_list, start_index=1, model=None):
    logger = _module_log
    for i, item in enumerate(toc_items):
        if "physical_index" not in item:
            # logger.info(f"fix item: {item}")
            # Find previous physical_index
            prev_physical_index = 0  # Default if no previous item exists
            for j in range(i - 1, -1, -1):
                if toc_items[j].get("physical_index") is not None:
                    prev_physical_index = toc_items[j]["physical_index"]
                    break

            # Find next physical_index
            next_physical_index = -1  # Default if no next item exists
            for j in range(i + 1, len(toc_items)):
                if toc_items[j].get("physical_index") is not None:
                    next_physical_index = toc_items[j]["physical_index"]
                    break

            page_contents = []
            for pg_idx in range(prev_physical_index, next_physical_index + 1):
                # Add bounds checking to prevent IndexError
                list_index = pg_idx - start_index
                if list_index >= 0 and list_index < len(page_list):
                    page_text = f"<physical_index_{pg_idx}>\n{page_list[list_index][0]}\n<physical_index_{pg_idx}>\n\n"
                    page_contents.append(page_text)
                else:
                    continue

            item_copy = copy.deepcopy(item)
            del item_copy["page"]
            result = annotate_page_numbers(page_contents, item_copy, model)
            if isinstance(result[0]["physical_index"], str) and result[0]["physical_index"].startswith(
                "<physical_index"
            ):
                item["physical_index"] = int(result[0]["physical_index"].split("_")[-1].rstrip(">").strip())
                del item["page"]

    return toc_items


def scan_for_toc(page_list, opt=None):
    logger = _module_log
    toc_page_list = locate_toc_pages(start_page_index=0, page_list=page_list, opt=opt, logger=logger)
    if len(toc_page_list) == 0:
        logger.info("no toc found")
        return {"toc_content": None, "toc_page_list": [], "page_index_given_in_toc": "no"}
    else:
        logger.info("toc found")
        toc_json = parse_toc_sections(page_list, toc_page_list, opt.model)

        if toc_json["page_index_given_in_toc"] == "yes":
            logger.info("index found")
            return {
                "toc_content": toc_json["toc_content"],
                "toc_page_list": toc_page_list,
                "page_index_given_in_toc": "yes",
            }
        else:
            current_start_index = toc_page_list[-1] + 1

            while (
                toc_json["page_index_given_in_toc"] == "no"
                and current_start_index < len(page_list)
                and current_start_index < opt.toc_check_page_num
            ):
                additional_toc_pages = locate_toc_pages(
                    start_page_index=current_start_index, page_list=page_list, opt=opt, logger=logger
                )

                if len(additional_toc_pages) == 0:
                    break

                additional_toc_json = parse_toc_sections(page_list, additional_toc_pages, opt.model)
                if additional_toc_json["page_index_given_in_toc"] == "yes":
                    logger.info("index found")
                    return {
                        "toc_content": additional_toc_json["toc_content"],
                        "toc_page_list": additional_toc_pages,
                        "page_index_given_in_toc": "yes",
                    }

                else:
                    current_start_index = additional_toc_pages[-1] + 1
            logger.info("index not found")
            return {
                "toc_content": toc_json["toc_content"],
                "toc_page_list": toc_page_list,
                "page_index_given_in_toc": "no",
            }


################### fix incorrect toc #########################################################


def single_toc_item_index_fixer(section_title, content, model="gpt-4o-2024-11-20"):
    tob_extractor_prompt = """
    You are given a section title and several pages of a document, your job is to find the physical index of
        the start page of the section in the partial document.

    The provided pages contains tags like <physical_index_X> and <physical_index_X> to indicate the physical
        location of the page X.

    Reply in a JSON format:
    {
        "thinking": <explain which page, started and closed by <physical_index_X>, contains the start of this section>,
        "physical_index": "<physical_index_X>" (keep the format)
    }
    Directly return the final JSON structure. Do not output anything else."""

    prompt = tob_extractor_prompt + "\nSection Title: \n" + str(section_title) + "\nDocument pages: \n" + content
    response = call_model_sync(model=model, prompt=prompt)
    json_content = extract_json(response)
    return normalize_page_numbers(json_content["physical_index"])


async def repair_toc_errors(toc_with_page_number, page_list, incorrect_results, start_index=1, model=None):
    _module_log.info(f"start repair_toc_errors with {len(incorrect_results)} incorrect results")
    incorrect_indices = {result["list_index"] for result in incorrect_results}

    end_index = len(page_list) + start_index - 1

    incorrect_results_and_range_logs = []
    # Helper function to process and check a single incorrect item

    async def process_and_check_item(incorrect_item):
        logger = _module_log
        list_index = incorrect_item["list_index"]

        # Check if list_index is valid
        if list_index < 0 or list_index >= len(toc_with_page_number):
            # Return an invalid result for out - of - bounds indices
            return {
                "list_index": list_index,
                "title": incorrect_item["title"],
                "physical_index": incorrect_item.get("physical_index"),
                "is_valid": False,
            }

        # Find the previous correct item
        prev_correct = None
        for i in range(list_index - 1, -1, -1):
            if i not in incorrect_indices and i >= 0 and i < len(toc_with_page_number):
                physical_index = toc_with_page_number[i].get("physical_index")
                if physical_index is not None:
                    prev_correct = physical_index
                    break
        # If no previous correct item found, use start_index
        if prev_correct is None:
            prev_correct = start_index - 1

        # Find the next correct item
        next_correct = None
        for i in range(list_index + 1, len(toc_with_page_number)):
            if i not in incorrect_indices and i >= 0 and i < len(toc_with_page_number):
                physical_index = toc_with_page_number[i].get("physical_index")
                if physical_index is not None:
                    next_correct = physical_index
                    break
        # If no next correct item found, use end_index
        if next_correct is None:
            next_correct = end_index

        incorrect_results_and_range_logs.append(
            {
                "list_index": list_index,
                "title": incorrect_item["title"],
                "prev_correct": prev_correct,
                "next_correct": next_correct,
            }
        )

        page_contents = []
        for pg_idx in range(prev_correct, next_correct + 1):
            # Add bounds checking to prevent IndexError
            list_idx = pg_idx - start_index
            if list_idx >= 0 and list_idx < len(page_list):
                page_text = f"<physical_index_{pg_idx}>\n{page_list[list_idx][0]}\n<physical_index_{pg_idx}>\n\n"
                page_contents.append(page_text)
            else:
                continue
        content_range = "".join(page_contents)

        physical_index_int = single_toc_item_index_fixer(incorrect_item["title"], content_range, model)

        # Check if the result is correct
        check_item = incorrect_item.copy()
        check_item["physical_index"] = physical_index_int
        check_result = await verify_title_in_page(check_item, page_list, start_index, model)

        return {
            "list_index": list_index,
            "title": incorrect_item["title"],
            "physical_index": physical_index_int,
            "is_valid": check_result["answer"] == "yes",
        }

    # Process incorrect items concurrently
    tasks = [process_and_check_item(item) for item in incorrect_results]
    results = await asyncio.gather(*tasks, return_exceptions=True)
    for item, result in zip(incorrect_results, results):
        if isinstance(result, Exception):
            _module_log.info(f"Processing item {item} generated an exception: {result}")
            continue
    results = [result for result in results if not isinstance(result, Exception)]

    # Update the toc_with_page_number with the fixed indices and check for any invalid results
    invalid_results = []
    for result in results:
        if result["is_valid"]:
            # Add bounds checking to prevent IndexError
            list_idx = result["list_index"]
            if 0 <= list_idx < len(toc_with_page_number):
                toc_with_page_number[list_idx]["physical_index"] = result["physical_index"]
            else:
                # Index is out of bounds, treat as invalid
                invalid_results.append(
                    {
                        "list_index": result["list_index"],
                        "title": result["title"],
                        "physical_index": result["physical_index"],
                    }
                )
        else:
            invalid_results.append(
                {
                    "list_index": result["list_index"],
                    "title": result["title"],
                    "physical_index": result["physical_index"],
                }
            )

    _module_log.info(f"incorrect_results_and_range_logs: {incorrect_results_and_range_logs}")
    _module_log.info(f"invalid_results: {invalid_results}")

    return toc_with_page_number, invalid_results


async def repair_with_retry(toc_with_page_number, page_list, incorrect_results, start_index=1, model=None):
    _module_log.info("start repair_toc_errors")
    max_attempts = 3
    fix_attempt = 0
    current_toc = toc_with_page_number
    current_incorrect = incorrect_results

    while current_incorrect:
        _module_log.info(f"Fixing {len(current_incorrect)} incorrect results")

        current_toc, current_incorrect = await repair_toc_errors(
            current_toc, page_list, current_incorrect, start_index, model
        )

        fix_attempt += 1
        if fix_attempt >= max_attempts:
            _module_log.info("Maximum fix attempts reached")
            break

    return current_toc, current_incorrect


################### verify toc #########################################################


async def validate_toc(page_list, list_result, start_index=1, sample_size=None, model=None):
    logger = _module_log
    logger.info("start validate_toc")
    # Find the last non - None physical_index
    last_physical_index = None
    for item in reversed(list_result):
        if item.get("physical_index") is not None:
            last_physical_index = item["physical_index"]
            break

    # Early return if we don't have valid physical indices
    if last_physical_index is None or last_physical_index < len(page_list) / 2:
        return 0, []

    # Determine which items to check
    if sample_size is None:
        logger.info("check all items")
        sample_indices = range(0, len(list_result))
    else:
        sample_size = min(sample_size, len(list_result))
        logger.info(f"check {sample_size} items")
        # 使用 SystemRandom（OS 熵源）抽样，规避伪随机数安全告警
        sample_indices = random.SystemRandom().sample(range(0, len(list_result)), sample_size)

    # Prepare items with their list indices
    indexed_sample_list = []
    for idx in sample_indices:
        item = list_result[idx]
        # Skip items with None physical_index (these were invalidated by clip_page_indices)
        if item.get("physical_index") is not None:
            item_with_index = item.copy()
            item_with_index["list_index"] = idx  # Add the original index in list_result
            indexed_sample_list.append(item_with_index)

    # Run checks concurrently
    tasks = [verify_title_in_page(item, page_list, start_index, model) for item in indexed_sample_list]
    results = await asyncio.gather(*tasks)

    # Process results
    correct_count = 0
    incorrect_results = []
    for result in results:
        if result["answer"] == "yes":
            correct_count += 1
        else:
            incorrect_results.append(result)

    # Calculate accuracy
    checked_count = len(results)
    accuracy = correct_count / checked_count if checked_count > 0 else 0
    logger.info(f"accuracy: {accuracy * 100: .2f}%")
    return accuracy, incorrect_results


################### main process #########################################################


async def dispatch_processor(page_list, mode=None, toc_info=None, start_index=1, opt=None):
    toc_content = toc_info["content"] if toc_info else None
    toc_page_list = toc_info["pages"] if toc_info else None
    _module_log.info(mode)
    _module_log.info(f"start_index: {start_index}")

    if mode == "handle_numbered_toc":
        toc_with_page_number = handle_numbered_toc(
            toc_content, toc_page_list, page_list, toc_check_page_num=opt.toc_check_page_num, model=opt.model
        )
    elif mode == "handle_unnumbered_toc":
        toc_with_page_number = handle_unnumbered_toc(toc_content, toc_page_list, page_list, model=opt.model)
    else:
        toc_with_page_number = handle_missing_toc(
            page_list, start_index=start_index, model=opt.model, logger=_module_log
        )

    toc_with_page_number = [item for item in toc_with_page_number if item.get("physical_index") is not None]

    toc_with_page_number = clip_page_indices(
        toc_with_page_number, len(page_list), start_index=start_index, logger=_module_log
    )

    accuracy, incorrect_results = await validate_toc(
        page_list, toc_with_page_number, start_index=start_index, model=opt.model
    )

    _module_log.info({"mode": "handle_numbered_toc", "accuracy": accuracy, "incorrect_results": incorrect_results})
    if accuracy == 1.0 and len(incorrect_results) == 0:
        return toc_with_page_number
    if accuracy > 0.6 and len(incorrect_results) > 0:
        toc_with_page_number, incorrect_results = await repair_with_retry(
            toc_with_page_number, page_list, incorrect_results, start_index=start_index, model=opt.model
        )

        return toc_with_page_number
    else:
        if mode == "handle_numbered_toc":
            return await dispatch_processor(
                page_list,
                mode="handle_unnumbered_toc",
                toc_info={"content": toc_content, "pages": toc_page_list},
                start_index=start_index,
                opt=opt,
            )
        elif mode == "handle_unnumbered_toc":
            return await dispatch_processor(page_list, mode="handle_missing_toc", start_index=start_index, opt=opt)
        else:
            # 不再抛出异常，而是返回一个默认的TOC结构
            _module_log.warning("所有处理模式都失败，返回默认TOC结构")
            # 创建一个简单的默认结构，包含整个文档
            default_toc = [
                {
                    "structure": "1",
                    "title": "文档内容",
                    "physical_index": start_index,
                    "end_index": start_index + len(page_list) - 1,
                }
            ]
            return default_toc


async def split_large_nodes(node, page_list, opt=None, logger=None):
    node_page_list = page_list[node["start_index"] - 1: node["end_index"]]
    token_num = sum([page[1] for page in node_page_list])

    page_range_exceeded = node["end_index"] - node["start_index"] > opt.max_page_num_each_node
    token_exceeded = token_num >= opt.max_token_num_each_node
    if page_range_exceeded and token_exceeded:
        logger.info(
            "large node: ",
            node["title"],
            "start_index: ",
            node["start_index"],
            "end_index: ",
            node["end_index"],
            "token_num: ",
            token_num,
        )

        node_toc_tree = await dispatch_processor(
            node_page_list, mode="handle_missing_toc", start_index=node["start_index"], opt=opt
        )
        node_toc_tree = await verify_title_at_start_batch(node_toc_tree, page_list, model=opt.model, logger=logger)

        # Filter out items with None physical_index before finalize_structure
        valid_node_toc_items = [item for item in node_toc_tree if item.get("physical_index") is not None]

        if valid_node_toc_items and node["title"].strip() == valid_node_toc_items[0]["title"].strip():
            node["nodes"] = finalize_structure(valid_node_toc_items[1:], node["end_index"])
            node["end_index"] = (
                valid_node_toc_items[1]["start_index"] if len(valid_node_toc_items) > 1 else node["end_index"]
            )
        else:
            node["nodes"] = finalize_structure(valid_node_toc_items, node["end_index"])
            node["end_index"] = valid_node_toc_items[0]["start_index"] if valid_node_toc_items else node["end_index"]

    if "nodes" in node and node["nodes"]:
        tasks = [split_large_nodes(child_node, page_list, opt, logger=logger) for child_node in node["nodes"]]
        await asyncio.gather(*tasks)

    return node


async def build_structure_tree(page_list, opt, doc=None, logger=None):
    check_toc_result = scan_for_toc(page_list, opt)
    logger.info(check_toc_result)

    if (
        check_toc_result.get("toc_content")
        and check_toc_result["toc_content"].strip()
        and check_toc_result["page_index_given_in_toc"] == "yes"
    ):
        toc_with_page_number = await dispatch_processor(
            page_list,
            mode="handle_numbered_toc",
            start_index=1,
            toc_info={"content": check_toc_result["toc_content"], "pages": check_toc_result["toc_page_list"]},
            opt=opt,
        )
    else:
        toc_with_page_number = await dispatch_processor(page_list, mode="handle_missing_toc", start_index=1, opt=opt)

    toc_with_page_number = insert_preface(toc_with_page_number)
    toc_with_page_number = await verify_title_at_start_batch(
        toc_with_page_number, page_list, model=opt.model, logger=logger
    )

    # Filter out items with None physical_index before post_processings
    valid_toc_items = [item for item in toc_with_page_number if item.get("physical_index") is not None]

    toc_tree = finalize_structure(valid_toc_items, len(page_list))
    tasks = [split_large_nodes(node, page_list, opt, logger=logger) for node in toc_tree]
    await asyncio.gather(*tasks)

    return toc_tree


def extract_toc_main(doc, opt=None):
    logger = LogCollector(doc)

    is_valid_pdf = (isinstance(doc, str) and os.path.isfile(doc) and doc.lower().endswith(".pdf")) or isinstance(
        doc, BytesIO
    )
    if not is_valid_pdf:
        raise ValueError("Unsupported input type. Expected a PDF file path or BytesIO object.")

    _module_log.info("Parsing PDF...")
    page_list = tokenize_pages(doc)

    _module_log.info({"total_page_number": len(page_list)})
    _module_log.info({"total_token": sum([page[1] for page in page_list])})

    async def page_index_builder():
        structure = await build_structure_tree(page_list, opt, doc=doc, logger=logger)
        if opt.if_add_node_id == "yes":
            assign_node_ids(structure)
        if opt.if_add_node_text == "yes":
            attach_node_content(structure, page_list)
        if opt.if_add_node_summary == "yes":
            if opt.if_add_node_text == "no":
                attach_node_content(structure, page_list)
            await generate_node_summaries(structure, model=opt.model)
            if opt.if_add_node_text == "no":
                strip_node_content(structure)
            if opt.if_add_doc_description == "yes":
                # Create a clean structure without unnecessary fields for description generation
                clean_structure = prepare_desc_input(structure)
                doc_description = describe_document(clean_structure, model=opt.model)
                return {
                    "doc_name": read_doc_title(doc),
                    "doc_description": doc_description,
                    "structure": structure,
                }
        return {
            "doc_name": read_doc_title(doc),
            "structure": structure,
        }

    return asyncio.run(page_index_builder())


def page_index(doc, **kwargs):
    user_opt = {k: v for k, v in kwargs.items() if v is not None}
    opt = Settings().load(user_opt)
    return extract_toc_main(doc, opt)


def clip_page_indices(toc_with_page_number, page_list_length, start_index=1, logger=None):
    """
    Validates and truncates physical indices that exceed the actual document length.
    This prevents errors when TOC references pages that don't exist in the document (e.g. the file is broken
        or incomplete).
    """
    if not toc_with_page_number:
        return toc_with_page_number

    max_allowed_page = page_list_length + start_index - 1
    truncated_items = []

    for i, item in enumerate(toc_with_page_number):
        if item.get("physical_index") is not None:
            original_index = item["physical_index"]
            if original_index > max_allowed_page:
                item["physical_index"] = None
                truncated_items.append({"title": item.get("title", "Unknown"), "original_index": original_index})
                if logger:
                    logger.info(
                        "Removed physical_index for %r (was %d, too far beyond document)",
                        item.get("title", "Unknown"),
                        original_index,
                    )

    if truncated_items and logger:
        logger.info(f"Total removed items: {len(truncated_items)}")

    logger.info(f"Document validation: {page_list_length} pages, max allowed index: {max_allowed_page}")
    if truncated_items:
        logger.info(f"Truncated {len(truncated_items)} TOC items that exceeded document length")

    return toc_with_page_number
