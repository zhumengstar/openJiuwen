const fs = require('fs');

let content = fs.readFileSync('CR0000000001.json', 'utf-8');
fs.writeFileSync('CR0000000001.json.backup2', content);

// Replace the problematic pattern: within JSON array string elements,
// escape quotes that appear in the middle of the content
// Pattern: "....text"moretext".....",
// Should be: "....text\"moretext\".....",

const lines = content.split('\n');
const fixed = [];

for (let i = 0; i < lines.length; i++) {
  let line = lines[i];
  const trimmed = line.trim();
  
  // Check if this is an array element (starts with " and ends with ", or ")
  if (trimmed.startsWith('"') && (trimmed.endsWith('",') || trimmed === '"]')) {
    // Get leading spaces
    const leadingSpaces = line.match(/^(\s*)/)[0];
    
    // Find the actual string content (between first " and last " or ",)
    const firstQuote = line.indexOf('"');
    let lastQuote;
    if (trimmed.endsWith('",')) {
      lastQuote = line.lastIndexOf('"', line.length - 2);
    } else {
      lastQuote = line.lastIndexOf('"');
    }
    
    if (firstQuote !== lastQuote && firstQuote !== -1) {
      // Extract parts
      const stringContent = line.substring(firstQuote + 1, lastQuote);
      const ending = line.substring(lastQuote);
      
      // Escape quotes in the content
      const escapedContent = stringContent.replace(/"/g, '\\"');
      
      // Reconstruct
      line = leadingSpaces + '"' + escapedContent + ending;
    }
  }
  
  fixed.push(line);
}

const result = fixed.join('\n');

// Verify
try {
  JSON.parse(result);
  console.log('✓ Valid JSON!');
  fs.writeFileSync('CR0000000001.json', result);
  console.log('✓ Fixed and saved');
} catch (e) {
  console.error('✗ Error:', e.message);
}
